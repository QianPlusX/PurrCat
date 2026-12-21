import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {normalizeWebSearchConfig, webSearch, webSearchConfigured, createWebSearchMcpHandler, MAX_SEARCH_COUNT, MAX_SEARCH_RESPONSE_BYTES} from "../runtime/web-search-proxy.mjs";

const received = [];
const server = http.createServer((req, res) => {
  let body = "";
  req.on("data", chunk => { body += chunk; });
  req.on("end", () => {
    received.push({method: req.method, url: req.url, headers: req.headers, body});
    const url = new URL(req.url, "http://127.0.0.1");
    res.setHeader("content-type", "application/json");
    if (url.pathname === "/search" && req.headers.authorization === "Bearer good-key") {
      res.end(JSON.stringify({results: [
        {title: "Release <strong>notes</strong>", url: "https://example.com/a", content: "Version 1.2 shipped.", published_date: "2026-01-02"},
        {title: "", url: "https://example.com/b", content: "Unnamed page."},
      ]}));
      return;
    }
    if (url.pathname === "/res/v1/web/search") {
      res.end(JSON.stringify({web: {results: [{title: "Brave &amp; Co&#39;s hit", url: "https://brave.example/x", description: "Brave &quot;says&quot;"}]}}));
      return;
    }
    if (url.pathname === "/contextdev-401") {
      res.statusCode = 401;
      res.end(JSON.stringify({error_code: "NOT_FOUND", message: "endpoint not found"}));
      return;
    }
    if (url.pathname === "/jina") {
      res.end(JSON.stringify({data: [
        {title: "Jina hit", url: "https://jina.example/y", content: "Jina text", date: "2026-02-03"},
        {title: "Jina desc fallback", url: "https://jina.example/z", content: "", description: "Fallback description"},
      ]}));
      return;
    }
    if (url.pathname === "/you") {
      res.end(JSON.stringify({results: {web: [{title: "You hit", url: "https://you.example/1", snippets: ["You snippet"]}]}}));
      return;
    }
    if (url.pathname === "/v1/agents/search") {
      res.end(JSON.stringify({results: {web: [{title: "You free hit", url: "https://you.example/free", description: "Free desc"}]}}));
      return;
    }
    if (url.pathname === "/wsa") {
      res.end(JSON.stringify({Response: {Pages: [
        JSON.stringify({title: "元宝结果", url: "https://yuanbao.example/1", passage: "元宝结果", content: "完整正文内容", date: "2026-12-01"}),
      ]}}));
      return;
    }
    if (url.pathname === "/wsa-err") {
      res.end(JSON.stringify({Response: {Error: {Code: "AuthFailure.InvalidKey", Message: "API KEY 错误"}}}));
      return;
    }
    if (url.pathname === "/contextdev-free") {
      res.end(JSON.stringify({results: [{title: "Ctx free", url: "https://docs.kotlinlang.org/1", description: "Keyless description"}]}));
      return;
    }
    if (url.pathname === "/tinyfish") {
      res.end(JSON.stringify({results: [{title: "TinyFish hit", url: "https://tinyfish.example/1", snippet: "", text: "TF fallback"}]}));
      return;
    }
    if (url.pathname === "/nonjson-secret") {
      res.statusCode = 502;
      res.setHeader("content-type", "text/plain");
      res.end("upstream error with key shortk and sk-secret-123");
      return;
    }
    if (url.pathname === "/cross-port-redirect") {
      res.statusCode = 308;
      res.setHeader("location", "http://127.0.0.1:1/steal");
      res.end("{}");
      return;
    }
    if (url.pathname === "/oversized") {
      res.end("x".repeat(MAX_SEARCH_RESPONSE_BYTES + 1024));
      return;
    }
    if (url.pathname === "/volc") {
      res.end(JSON.stringify({ResponseMetadata: {Error: {CodeN: 10406, Message: "free searches spent"}}, Result: {WebResults: []}}));
      return;
    }
    if (url.pathname === "/empty") {
      res.end(JSON.stringify({results: []}));
      return;
    }
    if (url.pathname === "/redirect") {
      res.statusCode = 302;
      res.setHeader("location", "https://elsewhere.example/search");
      res.end("{}");
      return;
    }
    if (url.pathname === "/same-host-redirect") {
      res.statusCode = 308;
      res.setHeader("location", `/search${url.search}`);
      res.end("{}");
      return;
    }
    if (url.pathname === "/badkey") {
      res.statusCode = 401;
      res.end(JSON.stringify({error: {message: "the key sk-secret-123 is not valid"}}));
      return;
    }
    res.statusCode = 404;
    res.end("{}");
  });
});
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const base = `http://127.0.0.1:${server.address().port}`;

try {
  const config = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/search`});
  assert.deepEqual(config, {api: "tavily", key: "good-key", url: `${base}/search`});
  assert(webSearchConfigured(config));

  const tavily = await webSearch("  latest release  ", {n: 2, config, fetchImpl: fetch});
  assert(tavily.includes("1. Release notes — https://example.com/a"));
  assert(tavily.includes("Version 1.2 shipped."));
  assert(tavily.includes("2. https://example.com/b\nUnnamed page."), "a page with no title is named by its address, once");
  const tavilyCall = received.at(-1);
  assert.equal(tavilyCall.method, "POST");
  assert.equal(JSON.parse(tavilyCall.body).query, "latest release", "the query is trimmed before it is sent");
  assert.equal(JSON.parse(tavilyCall.body).max_results, 2);
  assert.equal(tavilyCall.headers.authorization, "Bearer good-key");

  const braveConfig = normalizeWebSearchConfig({api: "brave", key: "brave-key", url: `${base}/res/v1/web/search`});
  const brave = await webSearch("brave query", {n: MAX_SEARCH_COUNT + 5, config: braveConfig, fetchImpl: fetch});
  assert(brave.includes("Brave & Co's hit") && brave.includes('Brave "says"'), "HTML entities in search results are unescaped");
  const braveCall = received.at(-1);

  const ctxDevConfig = normalizeWebSearchConfig({api: "contextdev", key: "ctx-key-1234", url: `${base}/contextdev-401`});
  await assert.rejects(
    webSearch("ctx query", {n: 2, config: ctxDevConfig, fetchImpl: fetch}),
    error => error.message.includes("API Key 无效或已移除"),
    "Context.dev 401 NOT_FOUND explains invalid key",
  );
  assert.equal(braveCall.method, "GET");
  assert.equal(new URL(braveCall.url, base).searchParams.get("q"), "brave query");
  assert.equal(new URL(braveCall.url, base).searchParams.get("count"), String(MAX_SEARCH_COUNT), "a count above the cap is held to it");
  assert.equal(braveCall.headers["x-subscription-token"], "brave-key");

  const jinaConfig = normalizeWebSearchConfig({api: "jina", key: "jina-key", url: `${base}/jina`});
  const jina = await webSearch("jina query", {n: null, config: jinaConfig, fetchImpl: fetch});
  assert(jina.includes("Jina hit — https://jina.example/y"));
  assert(jina.includes("Fallback description"), "empty string content falls back to description");
  assert.equal(received.at(-1).headers["x-respond-with"], "no-content");

  const youConfig = normalizeWebSearchConfig({api: "you", key: "you-key-123", url: `${base}/you`});
  const you = await webSearch("you query", {n: 2, config: youConfig, fetchImpl: fetch});
  assert(you.includes("You hit"));
  assert.equal(received.at(-1).headers["x-api-key"], "you-key-123");
  assert.equal(received.at(-1).headers.authorization, undefined);

  const youFreeConfig = normalizeWebSearchConfig({api: "you", url: base});
  assert(webSearchConfigured(youFreeConfig), "You.com works without a key");
  const youFree = await webSearch("you free", {n: 3, config: youFreeConfig, fetchImpl: fetch});
  assert(youFree.includes("You free hit"));
  assert.equal(received.at(-1).method, "GET");
  assert(received.at(-1).url.startsWith("/v1/agents/search?"));
  assert.equal(received.at(-1).headers["x-api-key"], undefined);

  const ctxFreeConfig = normalizeWebSearchConfig({api: "contextdev", url: `${base}/contextdev-free`});
  assert(webSearchConfigured(ctxFreeConfig), "Context.dev works without a key");
  const ctxFree = await webSearch("ctx free", {n: 2, config: ctxFreeConfig, fetchImpl: fetch, allowedDomains: ["kotlinlang.org"], blockedDomains: ["spam.example"]});
  assert(ctxFree.includes("Keyless description"));
  const samples = ["spam.example", "notkotlinlang.org", "news.kotlinlang.org", "docs.kotlinlang.org"];
  const filterFixture = async () => Response.json({results:samples.map(host => ({title:host,url:"https://" + host + "/"}))});
  const filtered = await webSearch("topic", {config, fetchImpl:filterFixture, n:1, allowedDomains:["kotlinlang.org"], blockedDomains:["news.kotlinlang.org"]});
  assert.match(filtered, /docs\.kotlinlang\.org/);
  assert.doesNotMatch(filtered, /spam|notkotlinlang|news\./);
  await assert.rejects(webSearch("topic", {config, fetchImpl:filterFixture,allowedDomains:["no.example"]}), /没有找到/);
  assert.equal(JSON.parse(received.at(-1).body).query, "ctx free site:kotlinlang.org -site:spam.example");
  assert.equal(received.at(-1).headers.authorization, undefined);

  const wsaConfig = normalizeWebSearchConfig({api: "wsa", key: "wsa-key-123", url: `${base}/wsa`});
  const wsa = await webSearch("元宝测试", {n: 3, config: wsaConfig, fetchImpl: fetch});
  assert(wsa.includes("元宝结果 — https://yuanbao.example/1") && wsa.includes("完整正文内容"));
  assert.equal(JSON.parse(received.at(-1).body).Cnt, 10, "wsa rounds count up to nearest 10");
  const wsaErrConfig = normalizeWebSearchConfig({api: "wsa", key: "wsa-bad-key", url: `${base}/wsa-err`});
  await assert.rejects(
    webSearch("元宝错误", {n: 3, config: wsaErrConfig, fetchImpl: fetch}),
    error => error.message.includes("AuthFailure.InvalidKey") && error.message.includes("API Key"),
  );

  const tinyConfig = normalizeWebSearchConfig({api: "tinyfish", key: "tf-key-123", url: `${base}/tinyfish`});
  const tiny = await webSearch("tf query", {n: 2, config: tinyConfig, fetchImpl: fetch});
  assert(tiny.includes("TF fallback"));
  assert.equal(received.at(-1).headers["x-api-key"], "tf-key-123");
  assert.equal(received.at(-1).headers.authorization, undefined);

  const nonJsonShortKey = normalizeWebSearchConfig({api: "tavily", key: "shortk", url: `${base}/nonjson-secret`});
  await assert.rejects(
    webSearch("nonjson", {n: 2, config: nonJsonShortKey, fetchImpl: fetch}),
    error => error.message.includes("非 JSON") && !error.message.includes("shortk") && error.message.includes("***"),
    "non-JSON errors mask short keys completely",
  );

  const crossPortConfig = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/cross-port-redirect`});
  await assert.rejects(
    webSearch("cross port", {n: 2, config: crossPortConfig, fetchImpl: fetch}),
    error => error.message.includes("跨主机/端口"),
    "redirects to a different port on the same host are refused",
  );

  const oversizedConfig = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/oversized`});
  await assert.rejects(
    webSearch("huge", {n: 2, config: oversizedConfig, fetchImpl: fetch}),
    error => error.message.includes("上限"),
    "oversized search responses are rejected",
  );

  const volcConfig = normalizeWebSearchConfig({api: "volcengine", key: "volc-key", url: `${base}/volc`});
  await assert.rejects(
    webSearch("volc query", {n: 3, config: volcConfig, fetchImpl: fetch}),
    error => error.message.includes("10406 free searches spent") && error.message.includes("额度"),
    "an error reported inside a 200 reply is surfaced, not read as an empty search",
  );

  const emptyConfig = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/empty`});
  await assert.rejects(
    webSearch("nothing", {n: 3, config: emptyConfig, fetchImpl: fetch}),
    error => error.message.includes("没有找到任何页面"),
  );

  const badKey = normalizeWebSearchConfig({api: "tavily", key: "sk-secret-123", url: `${base}/badkey`});
  await assert.rejects(
    webSearch("bad key", {n: 3, config: badKey, fetchImpl: fetch}),
    error => error.message.includes("API Key") && !error.message.includes("sk-secret-123"),
    "a refused key is masked and explained",
  );

  await assert.rejects(
    webSearch("no config", {n: 3, config: normalizeWebSearchConfig({}), fetchImpl: fetch}),
    error => error.message.includes("尚未配置网页搜索"),
  );
  await assert.rejects(
    webSearch("bad count", {n: 1.5, config, fetchImpl: fetch}),
    error => error.message.includes("整数"),
  );
  assert.throws(
    () => normalizeWebSearchConfig({api: "tavily", key: "k", url: "ftp://example.com"}),
    /http\(s\)/,
  );
  assert.throws(() => normalizeWebSearchConfig({api: "tavily", key: "a b"}), /不能包含空白字符/);

  const redirectConfig = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/redirect`});
  await assert.rejects(
    webSearch("redirected", {n: 3, config: redirectConfig, fetchImpl: fetch}),
    error => error.message.includes("重定向") && error.message.includes("https://elsewhere.example") && error.message.includes("API 地址"),
    "a redirect is refused so the key is never sent to a host the user didn't name",
  );

  const sameHostConfig = normalizeWebSearchConfig({api: "tavily", key: "good-key", url: `${base}/same-host-redirect`});
  const followed = await webSearch("followed", {n: 3, config: sameHostConfig, fetchImpl: fetch});
  assert(followed.includes("https://example.com/a"), "a same-host redirect is followed so the key keeps working");
  const followedCall = received.at(-1);
  assert.equal(followedCall.method, "POST", "a 308 keeps the request method");
  assert.equal(followedCall.headers.authorization, "Bearer good-key", "the key is re-sent to the configured host");

  const broken = createWebSearchMcpHandler(null, "网页搜索配置无效：API 地址格式无效");
  const brokenCall = await broken({jsonrpc: "2.0", id: 9, method: "tools/call", params: {name: "web_search", arguments: {query: "x"}}});
  assert.equal(brokenCall.result.isError, true);
  assert(brokenCall.result.content[0].text.includes("API 地址格式无效"), "a damaged config answers with what to fix instead of blocking the session");

  const handle = createWebSearchMcpHandler(config);
  const init = await handle({jsonrpc: "2.0", id: 1, method: "initialize", params: {protocolVersion: "2025-03-26"}});
  assert.equal(init.result.serverInfo.name, "purrcat-websearch");
  assert.equal(init.result.protocolVersion, "2025-03-26");
  const listed = await handle({jsonrpc: "2.0", id: 2, method: "tools/list"});
  assert.equal(listed.result.tools.length, 2);
  assert.equal(listed.result.tools[0].name, "web_search");
  assert.equal(listed.result.tools[0].inputSchema.required[0], "query");
  assert.equal(listed.result.tools[1].name, "web_fetch");
  assert.equal(listed.result.tools[1].inputSchema.required[0], "url");
  const fetched = await handle({jsonrpc: "2.0", id: 6, method: "tools/call", params: {name: "web_fetch", arguments: {url: "file:///etc/passwd"}}});
  assert.equal(fetched.result.isError, true);
  assert(fetched.result.content[0].text.includes("web fetch failed") && fetched.result.content[0].text.includes("only http"), "the fetch tool answers its own errors");
  const called = await handle({jsonrpc: "2.0", id: 3, method: "tools/call", params: {name: "web_search", arguments: {query: "mcp search", count: 2}}});
  assert.equal(called.result.isError, undefined);
  assert(called.result.content[0].text.includes("Release notes"));
  const unknown = await handle({jsonrpc: "2.0", id: 4, method: "tools/call", params: {name: "other", arguments: {}}});
  assert.equal(unknown.error.code, -32602);
  const noMethod = await handle({jsonrpc: "2.0", id: 5, method: "resources/list"});
  assert.equal(noMethod.error.code, -32601);
  assert.equal(await handle({jsonrpc: "2.0", method: "notifications/initialized"}), null, "notifications are not answered");

  let disabled = true;
  const gated = createWebSearchMcpHandler(config, "", {isDisabled: () => disabled});
  const deniedSearch = await gated({jsonrpc: "2.0", id: 7, method: "tools/call", params: {name: "web_search", arguments: {query: "blocked"}}});
  assert.equal(deniedSearch.result.isError, true);
  assert(deniedSearch.result.content[0].text.includes("disabled"), "isDisabled blocks web_search even under bypassPermissions");
  const deniedFetch = await gated({jsonrpc: "2.0", id: 8, method: "tools/call", params: {name: "web_fetch", arguments: {url: "https://example.com"}}});
  assert.equal(deniedFetch.result.isError, true);
  assert(deniedFetch.result.content[0].text.includes("disabled"), "isDisabled blocks web_fetch even under bypassPermissions");
  disabled = false;
  const allowedAgain = await gated({jsonrpc: "2.0", id: 9, method: "tools/call", params: {name: "web_search", arguments: {query: "unblocked", count: 1}}});
  assert.equal(allowedAgain.result.isError, undefined);

  const hostPath = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../runtime/claude-host.mjs");
  const hostSrc = fs.readFileSync(hostPath, "utf8");
  assert.match(hostSrc, /import\s*\{[^}]*\bcreateHash\b[^}]*\}\s*from\s*["']node:crypto["']/, "claude-host.mjs imports createHash for webSearchKeyDigest");

  console.log("web-search-proxy: ok");
} finally {
  server.close();
}
