import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {prepareProviderRequest, validateRequestOptions} from "../runtime/provider-request-options.mjs";
import {matchResponseTransport} from "../runtime/provider-response-format.mjs";

const protocols = ["openai_chat", "openai_responses", "anthropic_messages", "google_gemini"];
const fixtures = {
  openai_chat: {id: "c1", object: "chat.completion", model: "test-model", choices: [{index: 0, message: {role: "assistant", content: "Hello", reasoning_content: "Thought", tool_calls: [{id: "call1", type: "function", function: {name: "lookup", arguments: '{"q":"test"}'}}]}, finish_reason: "tool_calls", logprobs: {content: [{token: "Hello", logprob: -0.1, bytes: [72,101,108,108,111], top_logprobs: []}], refusal: null}}], usage: {prompt_tokens: 12, completion_tokens: 5, total_tokens: 17}},
  openai_responses: {id: "r1", object: "response", status: "completed", model: "test-model", output: [{id: "think1", type: "reasoning", encrypted_content: "encrypted", summary: [{type: "summary_text", text: "Thought"}]}, {id: "msg1", type: "message", status: "completed", role: "assistant", content: [{type: "output_text", text: "Hello", annotations: [{type: "url_citation", url: "https://example.com", title: "Example", start_index: 0, end_index: 5}]}]}, {id: "fc1", type: "function_call", call_id: "call1", name: "lookup", arguments: '{"q":"test"}', status: "completed"}], usage: {input_tokens: 12, output_tokens: 5, total_tokens: 17}},
  anthropic_messages: {id: "m1", type: "message", role: "assistant", model: "test-model", content: [{type: "thinking", thinking: "Thought", signature: "signed-thought"}, {type: "text", text: "Hello", citations: [{type: "page_location", cited_text: "Hello", document_index: 0, start_page_number: 1, end_page_number: 1}]}, {type: "tool_use", id: "call1", name: "lookup", input: {q: "test"}}], stop_reason: "tool_use", stop_sequence: null, usage: {input_tokens: 12, output_tokens: 5, cache_read_input_tokens: 3}},
  google_gemini: {candidates: [{index: 0, content: {role: "model", parts: [{text: "Thought", thought: true, thoughtSignature: "c2lnbmVkLXRob3VnaHQ="}, {text: "Hello"}, {functionCall: {id: "call1", name: "lookup", args: {q: "test"}}, thoughtSignature: "c2lnbmVkLWNhbGw="}]}, finishReason: "STOP", groundingMetadata: {webSearchQueries: ["test"]}}], usageMetadata: {promptTokenCount: 12, candidatesTokenCount: 5, totalTokenCount: 17}},
};
const frame = (data, event) => (event ? `event: ${event}\n` : "") + `data: ${JSON.stringify(data)}\n\n`;
function fixtureStream(protocol) {
  const data = fixtures[protocol];
  if (protocol === "google_gemini") return frame(data);
  if (protocol === "openai_responses") return frame({type: "response.output_text.delta", item_id: "msg1", output_index: 1, content_index: 0, delta: "Hello"}, "response.output_text.delta") + frame({type: "response.reasoning_summary_text.delta", delta: "Thought"}, "response.reasoning_summary_text.delta") + frame({type: "response.output_item.added", output_index: 2, item: {...data.output[2], arguments: ""}}, "response.output_item.added") + frame({type: "response.function_call_arguments.delta", output_index: 2, delta: data.output[2].arguments}, "response.function_call_arguments.delta") + data.output.map((item, output_index) => frame({type: "response.output_item.done", output_index, item}, "response.output_item.done")).join("") + frame({type: "response.completed", response: data}, "response.completed");
  if (protocol === "openai_chat") return frame({...data, object: "chat.completion.chunk", choices: data.choices.map(c => ({index: c.index, delta: {...c.message, tool_calls: c.message.tool_calls.map((t, index) => ({index, ...t}))}, finish_reason: c.finish_reason}))}) + "data: [DONE]\n\n";
  return frame({type: "message_start", message: {...data, content: [], stop_reason: null}}, "message_start") + data.content.map((content_block, index) => {
    const start = {...content_block}, deltas = [];
    if (start.type === "text") { start.text = ""; deltas.push({type: "text_delta", text: content_block.text}); }
    if (start.type === "thinking") { start.thinking = ""; start.signature = ""; deltas.push({type: "thinking_delta", thinking: content_block.thinking}, {type: "signature_delta", signature: content_block.signature}); }
    if (start.type === "tool_use") { start.input = {}; deltas.push({type: "input_json_delta", partial_json: JSON.stringify(content_block.input)}); }
    return frame({type: "content_block_start", index, content_block: start}, "content_block_start") + deltas.map(delta => frame({type: "content_block_delta", index, delta}, "content_block_delta")).join("") + frame({type: "content_block_stop", index}, "content_block_stop");
  }).join("") + frame({type: "message_delta", delta: {stop_reason: data.stop_reason, stop_sequence: null}, usage: data.usage}, "message_delta") + frame({type: "message_stop"}, "message_stop");
}
for (const protocol of protocols) {
  const original = new Response(JSON.stringify(fixtures[protocol]), {headers: {"content-type": "application/json", "content-length": "100", "x-request-id": "test-request"}});
  const stream = await matchResponseTransport(original, protocol, true);
  assert.equal(stream.headers.get("content-length"), null);
  assert.equal(stream.headers.get("x-request-id"), "test-request");
  assert.deepEqual(await (await matchResponseTransport(stream, protocol, false)).json(), fixtures[protocol], `${protocol}: native round-trip lost data`);
  await assert.rejects(matchResponseTransport(new Response('data: {"type":"ping"}\n\n', {headers: {"content-type": "text/event-stream"}}), protocol, false), /before completion/);
}
const unknown = {parameters: {temperature: 0.3, maxOutputTokens: 1234, topP: 0.8}, streamMode: "non_stream"};
const prepared = prepareProviderRequest({protocol: "openai_chat", requestOptions: unknown}, "https://example.com/v1/chat/completions", {model: "gpt-5", max_tokens: 20, stream: true, stream_options: {include_usage: true}, temperature: 1}, {});
assert.equal(prepared.body.temperature, 0.3); assert.equal(prepared.body.max_completion_tokens, 1234); assert(!("max_tokens" in prepared.body)); assert(!("stream_options" in prepared.body));
assert.throws(() => validateRequestOptions({parameters: {temperature: 3}}), /范围/);
assert.throws(() => validateRequestOptions({parameters: {topK: 1.5}}), /范围/);
assert.throws(() => validateRequestOptions({overrides: {openai_chat: {messages: []}}}), /不能覆盖/);
assert.throws(() => validateRequestOptions({overrides: {openai_chat: JSON.parse('{"text":{"__proto__":{"polluted":true}}}')}}), /Invalid/);
assert.throws(() => prepareProviderRequest({requestOptions: {parameters: {thinkingBudget: 4096}}}, "https://example.com/v1/messages", {max_tokens: 4096}), /思考预算/);
const custom = prepareProviderRequest({requestOptions: {parameters: {maxOutputTokens: 100}, overrides: {google_gemini: {generationConfig: {temperature: 0.5, responseMimeType: "application/json"}}}}}, "https://example.com/models/test:generateContent", {generationConfig: {topP: 0.8}});
assert.deepEqual(custom.body.generationConfig, {topP: 0.8, maxOutputTokens: 100, temperature: 0.5, responseMimeType: "application/json"});

// Verify protocol-specific mappings, including false/zero values and nested agent settings.
const params = {temperature: 0, topP: 0, topK: 12, minP: 0.05, maxOutputTokens: 8000, frequencyPenalty: -1, presencePenalty: 0.5, seed: -42, stop: ["END"], reasoningEffort: "high", thinkingBudget: 2048, includeThoughts: false, verbosity: "low", responseFormat: "json", toolChoice: "required", parallelToolCalls: false, store: false, serviceTier: "priority"};
for (const protocol of protocols) {
  const suffix = protocol === "openai_chat" ? "/chat/completions" : protocol === "openai_responses" ? "/responses" : protocol === "anthropic_messages" ? "/messages" : "/models/test:generateContent";
  const request = prepareProviderRequest({requestOptions: {parameters: params}}, "https://example.com/v1" + suffix, {model: "test", max_tokens: 4096, generationConfig: {candidateCount: 1}, text: {format: {type: "text"}}});
  const body = request.body;
  if (protocol === "openai_chat") {
    assert.equal(body.top_k, 12); assert.equal(body.min_p, 0.05); assert.equal(body.seed, -42); assert.equal(body.reasoning_effort, "high"); assert.deepEqual(body.stop, ["END"]); assert.equal(body.parallel_tool_calls, false); assert.equal(body.store, false); assert.equal(body.service_tier, "priority"); assert.deepEqual(body.response_format, {type: "json_object"});
  } else if (protocol === "openai_responses") {
    assert.deepEqual(body.reasoning, {effort: "high"}); assert.deepEqual(body.text, {format: {type: "json_object"}, verbosity: "low"}); assert.equal(body.tool_choice, "required"); assert.equal(body.parallel_tool_calls, false); assert(!("stop" in body)); assert(!("top_k" in body));
  } else if (protocol === "anthropic_messages") {
    assert.deepEqual(body.thinking, {type: "enabled", budget_tokens: 2048}); assert.deepEqual(body.stop_sequences, ["END"]); assert.deepEqual(body.tool_choice, {type: "any", disable_parallel_tool_use: true}); assert(!("frequency_penalty" in body));
  } else {
    assert.equal(body.generationConfig.temperature, 0); assert.equal(body.generationConfig.topP, 0); assert.equal(body.generationConfig.candidateCount, 1); assert.equal(body.generationConfig.seed, -42); assert.deepEqual(body.generationConfig.thinkingConfig, {thinkingBudget: 2048, includeThoughts: false}); assert.equal(body.toolConfig.functionCallingConfig.mode, "ANY");
  }
}
assert.deepEqual(prepareProviderRequest({requestOptions: {parameters: params}}, "https://example.com/v1/messages/count_tokens", {messages: []}).body, {messages: []});

assert.equal(prepareProviderRequest({protocol: "plugin:custom"}, "https://example.com/messages", "custom wire payload").body, "custom wire payload");

const seen = [];
const server = http.createServer(async (req, res) => {
  const chunks = []; for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString() || "{}");
  const url = new URL(req.url, "http://localhost");
  const protocol = url.pathname.split("/")[1];
  const stream = protocol === "google_gemini" ? url.pathname.endsWith(":streamGenerateContent") : body.stream === true;
  seen.push({protocol, stream, url, body});
  res.writeHead(200, {"content-type": stream ? "text/event-stream" : "application/json"});
  res.end(stream ? fixtureStream(protocol) : JSON.stringify(fixtures[protocol]));
});
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const directory = fs.mkdtempSync(path.join(os.tmpdir(), "provider-parameters-"));
const child = spawn(process.execPath, [new URL("../runtime/provider-gateway.mjs", import.meta.url).pathname], {env: {...process.env, HOME: directory, USERPROFILE: directory}, stdio: ["pipe", "pipe", "pipe"]});
const lines = createInterface({input: child.stdout});
const pending = new Map(); let next = 0, stderr = "";
child.stderr.on("data", chunk => { stderr += chunk; });
lines.on("line", line => { const p = JSON.parse(line), request = pending.get(p.id); if (request) { clearTimeout(request.timer); pending.delete(p.id); if (p.error) request.reject(new Error(p.error.message)); else request.resolve(p.result); } });
const rpc = (method, params) => new Promise((resolve, reject) => { const id = ++next; const timer = setTimeout(() => reject(new Error(`${method} timeout: ${stderr}`)), 10000); pending.set(id, {resolve, reject, timer}); child.stdin.write(JSON.stringify({id, method, params}) + "\n"); });
try {
  const init = await rpc("initialize", {});
  // Persistent is a Codex session preset. The CLI has already resolved its wire value.
  const threadId = "11111111-2222-4333-8444-555555555555";
  await rpc("providers/sync", {providers: [{id: "effort", name: "Codex", protocol: "openai_responses",
    baseUrl: `http://127.0.0.1:${server.address().port}/openai_responses/v1`, authMode: "none"}], routingGroups: []});
  for (const [effort, expected] of [["persistent", "disabled"], ["custom_level", "custom_level"]]) {
    await rpc("providers/setCodexRoute", {threadId, scope: threadId, providerId: "effort", model: "gpt-6.3-astra", effort});
    const response = await fetch(`http://127.0.0.1:${init.port}/openai-responses/effort/sid/${threadId}/responses`, {
      method: "POST", headers: {authorization: `Bearer ${init.token}`, "content-type": "application/json"},
      body: JSON.stringify({model: "gpt-6.3-astra", input: "Hi", stream: false, reasoning: {effort: "disabled", summary: "auto"}}),
    });
    assert.equal(response.status, 200, await response.text());
    assert.deepEqual(seen.at(-1).body.reasoning, {effort: expected, summary: "auto"});
  }
  // An attached Codex thread keeps its original URL after changing the provider in chat.
  const oldScope = "be48a1fc-0bd2-4143-a3a9-58efbb42d4f8";
  const switched = "f14e33ba-87f5-43b1-bc9b-afef231733fe";
  await rpc("providers/sync", {providers: ["openai_responses", "openai_chat"].map(protocol => ({
    id: protocol, name: protocol, protocol, authMode: "none",
    baseUrl: `http://127.0.0.1:${server.address().port}/${protocol}/v1`,
  })), routingGroups: []});
  const oldRoute = {threadId: switched, scope: oldScope, providerId: "openai_responses", model: "old-model",
    effort: "xhigh", serviceTier: "fast"};
  await rpc("providers/setCodexRoute", oldRoute);
  await rpc("providers/setCodexRoute", {...oldRoute, scope: switched, providerId: "openai_chat", model: "model-b",
    effort: null, serviceTier: null});
  assert.deepEqual(await rpc("providers/codexRoute", {threadId: switched}),
    {scope: oldScope, providerId: "openai_chat", model: "model-b"});
  for (const [headers, model] of [[{"thread-id": switched}, "old-model"], [{}, "model-b"]]) {
    const before = seen.length;
    const res = await fetch(`http://127.0.0.1:${init.port}/openai-responses/openai_responses/sid/${oldScope}/responses`, {
      method: "POST", headers: {authorization: `Bearer ${init.token}`, "content-type": "application/json", ...headers},
      body: JSON.stringify({model, input: "Hi", stream: false}),
    });
    assert.equal(res.status, 200, await res.text());
    assert.equal(seen.length, before + 1);
    assert.equal(seen.at(-1).protocol, "openai_chat");
    assert.equal(seen.at(-1).body.model, "model-b");
    assert.equal(seen.at(-1).body.service_tier, undefined);
    assert.equal(seen.at(-1).body.reasoning_effort, undefined);
  }
  for (const protocol of ["openai_responses", "openai_chat"]) for (const effort of ["max", "ultra"]) {
    for (const override of [false, true]) {
      const requestOptions = override ? {parameters: {reasoningEffort: effort}} : {};
      await rpc("providers/sync", {providers: [{id: "effort", name: "Reasoning test", protocol,
        baseUrl: `http://127.0.0.1:${server.address().port}/${protocol}/v1`, authMode: "none", requestOptions}], routingGroups: []});
      const response = await fetch(`http://127.0.0.1:${init.port}/openai-responses/effort/responses`, {
        method: "POST", headers: {authorization: `Bearer ${init.token}`, "content-type": "application/json"},
        body: JSON.stringify({model: "gpt-6.1-sol", input: "Hi", stream: false, reasoning: {effort: override ? "high" : effort}}),
      });
      const raw = await response.text();
      assert.equal(response.status, 200, raw);
      const upstream = seen.at(-1).body;
      assert.equal(protocol === "openai_responses" ? upstream.reasoning?.effort : upstream.reasoning_effort, effort);
    }
  }
  let count = 0;
  for (const protocol of protocols) for (const streamMode of ["auto", "stream", "non_stream"]) {
    const overrides = {[protocol]: protocol === "google_gemini" ? {generationConfig: {topP: 0.7}} : {top_p: 0.7}};
    await rpc("providers/sync", {providers: [{id: "params", name: "Parameter test", protocol, baseUrl: `http://127.0.0.1:${server.address().port}/${protocol}/v1`, authMode: "none", requestOptions: {streamMode, parameters: {temperature: 0.3, topP: 0.8, maxOutputTokens: 8192}, overrides}}], routingGroups: []});
    for (const ingress of ["openai-responses", "anthropic", "gemini", "openai-chat"]) for (const stream of [true, false]) {
      const endpoint = ingress === "openai-responses" ? "/responses" : ingress === "anthropic" ? "/v1/messages" : ingress === "openai-chat" ? "/v1/chat/completions" : `/v1beta/models/test-model:${stream ? "streamGenerateContent" : "generateContent"}`;
      const body = ingress === "openai-responses" ? {model: "test-model", input: "Hi", stream, temperature: 1.0} : ingress === "gemini" ? {contents: [{role: "user", parts: [{text: "Hi"}]}], generationConfig: {temperature: 1.0}} : {model: "test-model", stream, max_tokens: 32, temperature: 1.0, messages: [{role: "user", content: "Hi"}]};
      const response = await fetch(`http://127.0.0.1:${init.port}/${ingress}/params${endpoint}`, {method: "POST", headers: {authorization: `Bearer ${init.token}`, "content-type": "application/json"}, body: JSON.stringify(body)});
      const raw = await response.text();
      const label = `${ingress} -> ${protocol}, ${streamMode}, client stream=${stream}`;
      assert.equal(response.status, 200, label + raw);
      assert.equal(response.headers.get("content-type").includes("text/event-stream"), stream, label);
      // Some SSE fixtures carry only the terminal response; verify the final data as well as transport.
      assert(raw.includes("Hello"), `${label}: text lost`);
      assert(raw.includes("lookup"), `${label}: tool call lost`);
      assert(/usage|TokenCount/.test(raw), `${label}: usage lost`);
      const request = seen.at(-1), gen = protocol === "google_gemini" ? request.body.generationConfig : request.body;
      assert.equal(gen.temperature, 0.3, label); assert.equal(gen[protocol === "google_gemini" ? "topP" : "top_p"], 0.7, label);
      assert.equal(gen[protocol === "google_gemini" ? "maxOutputTokens" : protocol === "openai_responses" ? "max_output_tokens" : "max_tokens"], 8192, label);
      assert.equal(request.stream, streamMode === "auto" ? stream : streamMode === "stream", label);
      if (protocol === "google_gemini") { assert.equal(request.url.searchParams.get("alt"), request.stream ? "sse" : null); assert(!("stream" in request.body)); }
      count++;
    }
  }
  console.log(`Provider parameters: ${count} gateway combinations, native response fidelity, validation and nested overrides passed.`);
} finally {
  for (const item of pending.values()) clearTimeout(item.timer);
  const exited = child.exitCode !== null || child.signalCode !== null
    ? Promise.resolve()
    : new Promise(resolve => {
        const timer = setTimeout(() => { try { child.kill("SIGKILL"); } catch {} resolve(); }, 2000);
        child.once("exit", () => { clearTimeout(timer); resolve(); });
      });
  child.kill();
  lines.close();
  server.closeAllConnections();
  await Promise.all([exited, new Promise(resolve => server.close(resolve))]);
  fs.rmSync(directory, {recursive: true, force: true, maxRetries: 5, retryDelay: 50});
}
