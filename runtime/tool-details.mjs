export function toolInputObject(value) {
  if (typeof value === "string") {
    try { value = JSON.parse(value); } catch { return null; }
  }
  return value && typeof value === "object" && !Array.isArray(value) ? value : null;
}

export function toolValueText(value) {
  if (value == null) return "";
  if (typeof value === "string") return value;
  if (Array.isArray(value)) return value.map(toolValueText).filter(Boolean).join("\n");
  if (typeof value !== "object") return String(value);
  const type = String(value.type || "").toLowerCase();
  if (type === "diff") return "";
  if (type === "image" || type === "audio") return `[${type}]${value.mimeType ? ` ${value.mimeType}` : ""}`;
  if (type === "content") return toolValueText(value.content ?? value.text);
  if (type === "resource") return toolValueText(value.resource?.text ?? value.resource?.uri);
  if (type === "text" && typeof value.text === "string") return value.text;
  if ((typeof value.stdout === "string" || typeof value.stderr === "string" ||
       typeof value.combinedOutput === "string" || typeof value.combined_output === "string") &&
      Object.keys(value).every(key => ["stdout", "stderr", "combinedOutput", "combined_output", "exitCode", "exit_code"].includes(key))) {
    return [value.stdout ?? value.combinedOutput ?? value.combined_output, value.stderr ? `stderr:\n${value.stderr}` : ""].filter(Boolean).join("\n");
  }
  if (Object.keys(value).length === 1 && ["text", "output", "content", "message"].some(k => Object.hasOwn(value, k))) {
    return toolValueText(Object.values(value)[0]);
  }
  return JSON.stringify(value, null, 2);
}

export function toolOutputText(rawOutput, content = []) {
  const parts = [toolValueText(rawOutput), toolValueText(content)].filter(s => s.trim());
  return parts.filter((s, i) => !parts.some((other, j) => j !== i && other.includes(s) && (other !== s || j < i))).join("\n");
}

/** The native error step has no body; result.error carries the actual failure. */
export function agyFailureMessage(resultError, stderr, exitCode) {
  let detail = resultError;
  if (!detail) {
    for (const line of String(stderr || "").split(/\r?\n/).reverse()) {
      if (!line.startsWith("AGY_ERROR: ")) continue;
      try { detail = JSON.parse(line.slice(11)).short_error; } catch {}
      if (detail) break;
    }
  }
  return (toolValueText(detail) || String(stderr || "").trim() || `Antigravity Stream-JSON 退出 · ${exitCode}`).slice(0, 1500);
}

/** Native stream-json uses tool_info; older bridges used top-level tool fields. */
export function agyToolDetails(step) {
  const info = step.tool_info && typeof step.tool_info === "object" ? step.tool_info : {};
  const name = step.tool_name || info.name;
  if (!name && ["user_input", "agent_response", "thinking", "thought", "plan", "send_message", "system_message", "error_message"].includes(step.step_type)) return null;
  const rawInput = step.tool_input ?? info.parameters ?? info.input;
  let rawOutput = step.tool_output ?? info.output;
  const error = info.error ?? step.error;
  if (error != null) rawOutput = rawOutput == null ? error : {output: rawOutput, error};
  return {
    title: String(name || step.step_type || "Tool"),
    status: step.state === "ERROR" || error != null ? "failed" : step.state === "DONE" ? "completed" : "in_progress",
    ...(rawInput != null ? {rawInput} : {}),
    ...(rawOutput != null ? {rawOutput} : {}),
  };
}
