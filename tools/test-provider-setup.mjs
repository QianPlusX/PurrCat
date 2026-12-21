import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {detectProviderEndpoint, normalizeProviderEndpoint} from "../runtime/provider-endpoints.mjs";

const root = fileURLToPath(new URL("../", import.meta.url));
const temporary = fs.mkdtempSync(path.join(os.tmpdir(), "galiais-provider-setup-"));
const requests = [];
const upstream = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString() || "{}");
  const url = new URL(req.url, "http://localhost");
  const route = url.pathname;
  requests.push({route, method: req.method, body, headers: req.headers});
  const json = (status, value) => { res.writeHead(status, {"Content-Type": "application/json"}); res.end(JSON.stringify(value)); };
  if (route.startsWith("/html")) { res.writeHead(200, {"Content-Type": "text/html"}); res.end("<html>Sign in</html>"); return; }
  if (route.startsWith("/generic")) return json(400, {error: {message: "Invalid request"}});
  if (route.startsWith("/unauthorized")) return json(401, {error: {message: "Invalid API key"}});
  if (route.startsWith("/limited")) return json(429, {error: {message: "Too many requests"}});
  if (route.startsWith("/models-only")) return req.method === "GET" ? json(200, {data: [{id: "test-model"}]}) : json(404, {error: {message: "Not found"}});
  if (route.startsWith("/anthropic") && req.headers["x-api-key"] !== "test-key") return json(401, {error: {message: "Invalid API key"}});
  if (route === "/gemini/v1beta/models") return json(200, {models: [{name: "models/gemini-test", supportedGenerationMethods: ["generateContent"]}]});
  if (route === "/gemini/v1beta/models/gemini-test:generateContent") return json(200, {
    candidates: [{content: {role: "model", parts: [{text: "OK"}]}, finishReason: "STOP"}], usageMetadata: {promptTokenCount: 1, candidatesTokenCount: 1},
  });
  const valid = new Map([
    ["/chat/v1/chat/completions", "chat"], ["/response-service/v1/responses", "responses"],
    ["/anthropic/v1/messages", "anthropic"], ["/versionless/chat/completions", "chat"],
    ["/chat/completions", "chat"], ["/v1/chat/completions", "chat"],
    ["/custom/messages", "anthropic"],
  ]);
  if (req.method === "GET" && ["/chat/v1/models", "/response-service/v1/models", "/anthropic/v1/models", "/versionless/models", "/models", "/v1/models", "/custom/models"].includes(route)) {
    return json(200, {data: [{id: "test-model"}]});
  }
  const type = valid.get(route);
  if (!type || req.method !== "POST") return json(404, {error: {message: "Not found"}});
  if (!body.model) return json(400, {error: {type: "invalid_request_error", message: "model is required"}});
  if (type === "anthropic") return json(200, {id: "msg_test", type: "message", role: "assistant", content: [{type: "text", text: "OK"}], usage: {input_tokens: 1, output_tokens: 1}});
  if (type === "responses") return json(200, {id: "resp_test", object: "response", status: "completed", model: body.model, output: [{type: "message", role: "assistant", content: [{type: "output_text", text: "OK"}]}], usage: {input_tokens: 1, output_tokens: 1}});
  return json(200, {id: "chat_test", object: "chat.completion", model: body.model, choices: [{index: 0, message: {role: "assistant", content: "OK"}, finish_reason: "stop"}], usage: {prompt_tokens: 1, completion_tokens: 1}});
});
await new Promise(resolve => upstream.listen(0, "127.0.0.1", resolve));
const address = `http://127.0.0.1:${upstream.address().port}`;
const gateway = spawn(process.execPath, [path.join(root, "runtime/provider-gateway.mjs")], {
  env: {...process.env, HOME: temporary, USERPROFILE: temporary}, stdio: ["pipe", "pipe", "pipe"],
});
let stderr = "";
gateway.stderr.on("data", chunk => { stderr += chunk; });
const lines = createInterface({input: gateway.stdout});
const pending = new Map();
let sequence = 0;
lines.on("line", line => {
  const packet = JSON.parse(line);
  const entry = pending.get(packet.id);
  if (!entry) return;
  pending.delete(packet.id);
  clearTimeout(entry.timer);
  if (packet.error) entry.reject(new Error(packet.error.message)); else entry.resolve(packet.result);
});
const rpc = (method, params) => new Promise((resolve, reject) => {
  const id = ++sequence;
  const timer = setTimeout(() => { pending.delete(id); reject(new Error(`${method} timed out: ${stderr}`)); }, 25000);
  pending.set(id, {resolve, reject, timer});
  gateway.stdin.write(JSON.stringify({id, method, params}) + "\n");
});
const provider = (baseUrl, overrides = {}) => ({id: "setup", name: "Setup test", protocol: "openai_chat", baseUrl, authMode: "bearer", apiKey: "test-key", models: ["test-model"], ...overrides});

try {
  const init = await rpc("initialize", {});
  const cases = [
    ["/chat", "openai_chat", "/chat/v1"],
    ["/response-service", "openai_responses", "/response-service/v1"],
    ["/anthropic", "anthropic_messages", "/anthropic"],
    ["/gemini", "google_gemini", "/gemini/v1beta"],
    ["/versionless", "openai_chat", "/versionless"],
    ["", "openai_chat", "/chat/completions"],
  ];
  for (const [prefix, protocol, expectedPath] of cases) {
    const before = requests.length;
    const detected = await rpc("providers/detect", {provider: provider(address + prefix)});
    assert.equal(detected.protocol, protocol, prefix);
    assert.equal(detected.baseUrl, address + expectedPath, prefix);
    assert.deepEqual(detected.models, [protocol === "google_gemini" ? "gemini-test" : "test-model"]);
    assert(requests.slice(before).every(request => request.method !== "POST" || Object.keys(request.body).length === 0), "Detection must not send a model or prompt");
    if (protocol === "anthropic_messages") assert.equal(detected.authMode, "x-api-key");
    if (protocol === "google_gemini") assert.equal(detected.authMode, "bearer"); // The fixture accepts the configured header.
    // The discovered configuration must work through the ordinary gateway after saving.
    const saved = provider(detected.baseUrl, {...detected, models: detected.models});
    const result = await rpc("providers/ping", {provider: saved, model: detected.models[0]});
    assert.equal(result.ok, true, `${prefix}: detected endpoint did not survive normalization`);
  }
  for (const [suffix, pattern] of [["/html", /未识别/], ["/generic", /未识别/], ["/models-only", /未识别/], ["/unauthorized", /认证/], ["/limited", /限制/]]) {
    await assert.rejects(rpc("providers/detect", {provider: provider(address + suffix)}), pattern);
  }
  const complete = [
    ["/chat/v1/chat/completions", "openai_chat", "/chat/v1/models"],
    ["/response-service/v1/responses", "openai_responses", "/response-service/v1/models"],
    ["/anthropic/v1/messages", "anthropic_messages", "/anthropic/v1/models"],
    ["/custom/messages", "anthropic_messages", "/custom/models"],
    ["/gemini/v1beta/models/gemini-test:generateContent", "google_gemini", "/gemini/v1beta/models"],
    ["/chat/completions", "openai_chat", "/models"],
  ];
  for (const [suffix, protocol, modelsPath] of complete) {
    const p = provider(address + suffix, {protocol, authMode: "x-api-key", models: [protocol === "google_gemini" ? "gemini-test" : "test-model"]});
    assert.equal(normalizeProviderEndpoint(p.baseUrl, protocol), p.baseUrl);
    const ping = await rpc("providers/ping", {provider: p});
    assert.equal(ping.ok, true, suffix);
    assert.equal(requests.at(-1).route, suffix);
    await rpc("providers/listModels", {provider: p});
    assert.equal(requests.at(-1).route, modelsPath);
  }
  const base = `http://127.0.0.1:${init.port}`;
  await rpc("providers/sync", {providers: [provider(address, {id: "root", autoDetectProtocol: true}),
    provider(address, {id: "legacy"}), provider(address + "/chat/v1/chat/completions", {id: "full"})], routingGroups: []});
  for (const id of ["root", "full", "legacy"]) {
    const response = await fetch(`${base}/openai-chat/${id}/v1/chat/completions`, {
      method: "POST", headers: {Authorization: `Bearer ${init.token}`, "Content-Type": "application/json"},
      body: JSON.stringify({model: "test-model", stream: false, messages: [{role: "user", content: "Check routing"}]}),
    });
    assert.equal(response.status, 200);
    assert.equal((await response.json()).choices[0].message.content, "OK");
    assert.equal(requests.at(-1).route, id === "root" ? "/v1/chat/completions" : id === "legacy" ? "/chat/completions" : "/chat/v1/chat/completions");
  }
  await assert.rejects(detectProviderEndpoint(provider(address + "/timeout"), async (_candidate, _url, init) => {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(resolve, 2000);
      init.signal.addEventListener("abort", () => { clearTimeout(timer); reject(init.signal.reason); }, {once: true});
    });
  }, {timeoutMs: 150, attemptTimeoutMs: 50}), /超时/);
  console.log("Provider setup: protocol detection, authentication, URL routing, failure handling and deadlines passed.");
} finally {
  for (const entry of pending.values()) clearTimeout(entry.timer);
  gateway.kill();
  lines.close();
  upstream.closeAllConnections();
  await new Promise(resolve => upstream.close(resolve));
  fs.rmSync(temporary, {recursive: true, force: true});
}
