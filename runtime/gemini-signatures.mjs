import {createHash} from "node:crypto";
import {Readable} from "node:stream";

// Relay routing suffixes are part of the opaque signature: never strip them.
// Carry the entire string in Gemini's bytes-compatible, reversible Base64 wire
// envelope. The checksum detects corruption, not authenticity (upstream's job).
const MAGIC = "Galiais/Gemini/thoughtSignature/v1/6f276e90-0571-4a19-b348-fdb8c932a571\n";
const MAGIC_BASE64_PREFIX = Buffer.from(MAGIC).toString("base64").slice(0, 64);
const FRAME_LIMIT = 8 * 1024 * 1024;
const JSON_LIMIT = 32 * 1024 * 1024;
const checksum = value => createHash("sha256").update(JSON.stringify(value)).digest("hex");

/** Go's base64.StdEncoding syntax: CR/LF allowed; pad bits need not be canonical. */
export function isGeminiBase64(value) {
  if (typeof value !== "string") return false;
  let length = 0, padding = 0;
  for (let i = 0; i < value.length; i++) {
    const c = value.charCodeAt(i);
    if (c === 13 || c === 10) continue;
    if (c === 61) { if (++padding > 2) return false; }
    else if (padding || !(c >= 65 && c <= 90 || c >= 97 && c <= 122 || c >= 48 && c <= 57 || c === 43 || c === 47)) return false;
    length++;
  }
  return length % 4 === 0 && (!padding || length >= 4);
}

export function encodeGeminiSignature(value) {
  if (typeof value !== "string" || isGeminiBase64(value)) return value;
  // JSON escaping preserves lone UTF-16 surrogates without UTF-8 loss.
  return Buffer.from(MAGIC + JSON.stringify([checksum(value), value])).toString("base64");
}

export function decodeGeminiSignature(value) {
  if (typeof value !== "string" || !value.startsWith(MAGIC_BASE64_PREFIX) || !isGeminiBase64(value)) return value;
  const bytes = Buffer.from(value, "base64");
  if (bytes.toString("base64") !== value) return value;
  const text = bytes.toString("utf8");
  if (!text.startsWith(MAGIC)) return value;
  try {
    const tuple = JSON.parse(text.slice(MAGIC.length));
    if (!Array.isArray(tuple) || tuple.length !== 2 || typeof tuple[1] !== "string" || isGeminiBase64(tuple[1])) return value;
    if (tuple[0] !== checksum(tuple[1]) || encodeGeminiSignature(tuple[1]) !== value) return value;
    return tuple[1];
  } catch { return value; }
}

function mapContent(content, mapSignature) {
  if (!Array.isArray(content?.parts)) return content;
  let changed = false;
  const parts = content.parts.map(part => {
    if (!part || typeof part !== "object" || typeof part.thoughtSignature !== "string") return part;
    const thoughtSignature = mapSignature(part.thoughtSignature);
    if (thoughtSignature === part.thoughtSignature) return part;
    changed = true;
    return {...part, thoughtSignature};
  });
  return changed ? {...content, parts} : content;
}

/** Immutable: retries/failover must retain the client's original signed history. */
export function restoreGeminiRequestSignatures(body) {
  if (body?.generateContentRequest) {
    const next = restoreGeminiRequestSignatures(body.generateContentRequest);
    if (next !== body.generateContentRequest) body = {...body, generateContentRequest: next};
  }
  if (!Array.isArray(body?.contents)) return body;
  let changed = false;
  const contents = body.contents.map(content => {
    const next = mapContent(content, decodeGeminiSignature);
    if (next !== content) changed = true;
    return next;
  });
  return changed ? {...body, contents} : body;
}

export function protectGeminiResponseSignatures(body) {
  if (!Array.isArray(body?.candidates)) return body;
  let changed = false;
  const candidates = body.candidates.map(candidate => {
    const content = mapContent(candidate?.content, encodeGeminiSignature);
    if (content === candidate?.content) return candidate;
    changed = true;
    return {...candidate, content};
  });
  return changed ? {...body, candidates} : body;
}

function protectFrame(frame) {
  const lines = frame.split(/\r\n|\n|\r/);
  const dataLines = lines.filter(line => line.startsWith("data:"));
  if (!dataLines.length) return frame;
  const data = dataLines.map(line => line.slice(5).replace(/^ /, "")).join("\n");
  if (data.trim() === "[DONE]") return frame;
  let parsed;
  try { parsed = JSON.parse(data); } catch { return frame; }
  const protectedBody = protectGeminiResponseSignatures(parsed);
  if (protectedBody === parsed) return frame;
  // Preserve event/id/retry/comments and untouched errors/DONE frames verbatim.
  const newline = frame.includes("\r\n") ? "\r\n" : frame.includes("\n") ? "\n" : "\r";
  let written = false;
  return lines.flatMap(line => {
    if (!line.startsWith("data:")) return [line];
    if (written) return [];
    written = true;
    return ["data: " + JSON.stringify(protectedBody)];
  }).join(newline);
}

async function* protectSse(stream) {
  const decoder = new TextDecoder("utf8", {fatal: true});
  let pending = "", frame = "", scanFrom = 0;
  const delimiter = /[\r\n]/g;
  // Parse complete SSE lines, not HTTP chunks. for-await cancels upstream on
  // consumer cancellation, and Readable applies backpressure without full buffering.
  for await (const chunk of stream) {
    pending += decoder.decode(chunk, {stream: true});
    for (;;) {
      delimiter.lastIndex = scanFrom;
      const match = delimiter.exec(pending);
      const end = match ? match.index : -1;
      if (end < 0) { scanFrom = pending.length; break; }
      if (pending[end] === "\r" && end === pending.length - 1) { scanFrom = end; break; }
      const length = end + (pending[end] === "\r" && pending[end + 1] === "\n" ? 2 : 1);
      const line = pending.slice(0, length);
      pending = pending.slice(length);
      scanFrom = 0;
      frame += line;
      if (Buffer.byteLength(frame) > FRAME_LIMIT) throw new Error("Gemini SSE frame exceeded 8 MB");
      if (/^(?:\r\n|\n|\r)$/.test(line)) { yield Buffer.from(protectFrame(frame)); frame = ""; }
    }
    if (Buffer.byteLength(pending) + Buffer.byteLength(frame) > FRAME_LIMIT) throw new Error("Gemini SSE frame exceeded 8 MB");
  }
  frame += pending + decoder.decode();
  if (Buffer.byteLength(frame) > FRAME_LIMIT) throw new Error("Gemini SSE frame exceeded 8 MB");
  if (frame) yield Buffer.from(protectFrame(frame));
}

/** Native Gemini only; transport matching and cross-protocol policy stay separate. */
export async function protectGeminiResponse(upstream) {
  if (!upstream.ok || !upstream.body) return upstream;
  const ct = upstream.headers.get("content-type") || "";
  let body;
  if (/text\/event-stream/i.test(ct)) {
    body = Readable.toWeb(Readable.from(protectSse(upstream.body)));
  } else if (/application\/json/i.test(ct)) {
    const chunks = [];
    let size = 0;
    for await (const chunk of upstream.body) {
      size += chunk.byteLength;
      if (size > JSON_LIMIT) throw new Error("Gemini response exceeded 32 MB");
      chunks.push(chunk);
    }
    const raw = Buffer.concat(chunks).toString("utf8");
    const parsed = JSON.parse(raw);
    const protectedBody = protectGeminiResponseSignatures(parsed);
    body = protectedBody === parsed ? raw : JSON.stringify(protectedBody);
  } else return upstream;
  const headers = new Headers(upstream.headers);
  for (const name of ["content-length", "content-encoding", "etag", "content-md5"]) headers.delete(name);
  const response = new Response(body, {status: upstream.status, statusText: upstream.statusText, headers});
  response.providerStreamed = upstream.providerStreamed;
  return response;
}
