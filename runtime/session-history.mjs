import {randomUUID} from "node:crypto";

export function historyWindow(messages, cursor, limit, isPrompt, messageId) {
  if (!Number.isSafeInteger(limit) || limit < 1 || limit > 100) throw new Error("历史分页大小无效");
  let end = messages.length;
  if (cursor != null) {
    const separator = typeof cursor === "string" ? cursor.indexOf(":") : -1;
    const cursorId = separator >= 0 ? cursor.slice(separator + 1) : "";
    let parsed = separator > 0 ? Number(cursor.slice(0, separator)) : -1;
    // 会话重建或消息重排后旧索引会失效；按消息 id 重新定位，找不到才回退到最新页，避免旧历史永久打不开。
    if (!Number.isSafeInteger(parsed) || parsed < 1 || parsed >= messages.length ||
        String(messageId(messages[parsed]) ?? "") !== cursorId) {
      const index = cursorId ? messages.findIndex(m => String(messageId(m) ?? "") === cursorId) : -1;
      parsed = index >= 1 ? index : messages.length;
    }
    end = parsed;
  }
  let start = end;
  let prompts = 0;
  while (start > 0) {
    start--;
    if (isPrompt(messages[start]) && ++prompts === limit) break;
  }
  return {start, end, nextCursor: start > 0 ? `${start}:${messageId(messages[start]) ?? ""}` : null};
}

// 单轮可能包含很长的工具输出。分块传输同一份快照，保留文本及工具调用和结果的对应关系。
const chunkChars = 256 * 1024;
const transfers = new Map();

export function historyResponse(owner, value) {
  const json = JSON.stringify(value);
  if (json.length <= chunkChars) return value;
  if (transfers.size >= 8) throw new Error("正在读取多个历史页面，请稍后重试");
  const transfer = randomUUID();
  const timer = setTimeout(() => transfers.delete(transfer), 120_000);
  timer.unref();
  transfers.set(transfer, {owner, json, timer});
  return readHistoryChunk(owner, transfer, 0);
}

export function readHistoryChunk(owner, transfer, offset) {
  const entry = transfers.get(transfer);
  if (!entry || entry.owner !== owner) throw new Error("历史分页已过期，请重试");
  if (!Number.isSafeInteger(offset) || offset < 0 || offset >= entry.json.length) throw new Error("历史分块位置无效");
  let end = Math.min(offset + chunkChars, entry.json.length);
  const last = entry.json.charCodeAt(end - 1);
  if (end < entry.json.length && last >= 0xd800 && last <= 0xdbff) end--;
  const chunk = entry.json.slice(offset, end);
  const done = end === entry.json.length;
  if (done) {
    clearTimeout(entry.timer);
    transfers.delete(transfer);
  } else {
    entry.timer.refresh();
  }
  return {transfer, offset, chunk, done};
}
