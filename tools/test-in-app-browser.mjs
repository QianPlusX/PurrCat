import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import {fileURLToPath} from "node:url";
import {PluginKernel} from "../runtime/plugin-kernel.mjs";
import {startPluginControlServer} from "../runtime/host-control-server.mjs";
import {createHostControlMcpHandler, HOST_CONTROL_MCP_TOOLS} from "../runtime/host-control-mcp.mjs";
import {runGaliaisCli} from "../runtime/galiais-cli.mjs";
import {isLocalOnlyToolName} from "../runtime/security-policy.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const runtimeDir = path.resolve(__dirname, "../runtime");

function createMockDomSandbox() {
  const hostMessages = [];
  class MockNode {
    constructor(tag, attrs = {}) {
      this.nodeType = 1;
      this.tagName = tag.toUpperCase();
      this.attributes = {...attrs};
      this.id = attrs.id || "";
      this.className = attrs.class || "";
      this.children = [];
      this.childNodes = [];
      this.parentElement = null;
      this.style = {cssText: ""};
      this.textContent = attrs.text || "";
      this.innerText = attrs.text || "";
      this.text = attrs.text || "";
      this.value = attrs.value || "";
      this._selectedIndex = 0;
      this.type = attrs.type || "";
      this.hidden = false;
      this.disabled = false;
      this.checked = false;
      this.tabIndex = -1;
      this.isConnected = true;
      this._listeners = new Map();
      this._rect = attrs.rect || {left: 10, top: 20, width: 120, height: 36, right: 130, bottom: 56};
    }
    set selectedIndex(i) {
      this._selectedIndex = i;
      if (this.options && this.options[i]) this.value = this.options[i].value;
    }
    get selectedIndex() { return this._selectedIndex; }
    appendChild(child) {
      child.parentElement = this;
      this.children.push(child);
      this.childNodes.push(child);
      return child;
    }
    getAttribute(k) { return Object.hasOwn(this.attributes, k) ? this.attributes[k] : null; }
    setAttribute(k, v) { this.attributes[k] = String(v); if (k === "id") this.id = String(v); }
    removeAttribute(k) { delete this.attributes[k]; }
    hasAttribute(k) { return Object.hasOwn(this.attributes, k); }
    getBoundingClientRect() { return this._rect; }
    attachShadow() {
      const s = new MockNode("shadow");
      this._shadow = s;
      return s;
    }
    addEventListener(name, fn) {
      if (!this._listeners.has(name)) this._listeners.set(name, []);
      this._listeners.get(name).push(fn);
    }
    dispatchEvent(ev) {
      const fns = this._listeners.get(ev.type) || [];
      fns.forEach(fn => fn(ev));
      return true;
    }
    focus() { document.activeElement = this; }
    scrollIntoView() {}
    closest(sel) {
      let cur = this;
      while (cur) {
        if (sel === "[data-galiais-internal='1']" && cur.getAttribute("data-galiais-internal") === "1") return cur;
        cur = cur.parentElement;
      }
      return null;
    }
    querySelectorAll(sel) {
      const out = [];
      const visit = node => {
        if (matchesSimpleSelector(node, sel)) out.push(node);
        for (const c of node.children) visit(c);
      };
      for (const c of this.children) visit(c);
      return out;
    }
    querySelector(sel) { return this.querySelectorAll(sel)[0] || null; }
  }

  function matchesSimpleSelector(node, sel) {
    if (!node || node.nodeType !== 1) return false;
    return sel.split(",").some(part => {
      const s = part.trim();
      if (!s) return false;
      if (s.startsWith("#")) return node.id === s.slice(1);
      if (s === "form[toolname]") return node.tagName === "FORM" && node.hasAttribute("toolname");
      if (s === "input[name],textarea[name],select[name]" || s === "input[name]") return node.tagName === "INPUT" && node.hasAttribute("name");
      if (s.startsWith("[data-testid=")) {
        const m = s.match(/data-testid="([^"]+)"/);
        return m && node.getAttribute("data-testid") === m[1];
      }
      if (s.startsWith("[name=")) {
        const m = s.match(/name="([^"]+)"/);
        return m && node.getAttribute("name") === m[1];
      }
      return node.tagName.toLowerCase() === s.toLowerCase();
    });
  }

  const html = new MockNode("html");
  const head = new MockNode("head");
  const body = new MockNode("body");
  html.appendChild(head);
  html.appendChild(body);

  const btn = new MockNode("button", {id: "submit-btn", text: "Sign in", "data-testid": "login-btn"});
  let clickedCount = 0;
  btn.addEventListener("click", () => { clickedCount += 1; });
  const email = new MockNode("input", {id: "email-input", type: "text", placeholder: "Email address", value: ""});
  const select = new MockNode("select", {id: "plan-select"});
  const optFree = new MockNode("option", {value: "free", text: "Free Plan"});
  const optPro = new MockNode("option", {value: "pro", text: "Pro Plan"});
  select.appendChild(optFree);
  select.appendChild(optPro);
  select.options = [optFree, optPro];
  const zeroWrapper = new MockNode("div", {id: "contents-wrap", rect: {left: 0, top: 0, width: 0, height: 0, right: 0, bottom: 0}});
  const nestedBtn = new MockNode("button", {id: "nested-btn", text: "Inside Contents"});
  zeroWrapper.appendChild(nestedBtn);
  const form = new MockNode("form", {id: "search-form", toolname: "search_docs", tooldescription: "Search site docs"});
  const qInput = new MockNode("input", {name: "q", type: "text", placeholder: "Query"});
  let formSubmitted = false;
  form.requestSubmit = () => { formSubmitted = true; };
  form.appendChild(qInput);
  body.appendChild(btn);
  body.appendChild(email);
  body.appendChild(select);
  body.appendChild(zeroWrapper);
  body.appendChild(form);

  const document = {
    documentElement: html,
    head,
    body,
    title: "PurrCat Demo",
    activeElement: body,
    createElement: tag => new MockNode(tag),
    getElementById: id => html.querySelector("#" + id),
    querySelector: sel => html.querySelector(sel),
    querySelectorAll: sel => html.querySelectorAll(sel),
    elementFromPoint: () => btn,
  };

  class MockEvent {
    constructor(type, init = {}) {
      this.type = type;
      this.defaultPrevented = false;
      Object.assign(this, init);
    }
    preventDefault() { this.defaultPrevented = true; }
    stopPropagation() {}
  }

  const sandbox = {
    console: {log() {}, info() {}, warn() {}, error() {}, debug() {}},
    setTimeout,
    clearTimeout,
    document,
    location: {href: "https://demo.purrcat.dev/login"},
    navigator: {},
    URL,
    innerWidth: 390,
    innerHeight: 844,
    scrollX: 0,
    scrollY: 0,
    scrollBy() {},
    addEventListener() {},
    Event: MockEvent,
    MouseEvent: MockEvent,
    PointerEvent: MockEvent,
    KeyboardEvent: MockEvent,
    HTMLInputElement: class MockInput {},
    HTMLTextAreaElement: class MockTextarea {},
    getComputedStyle: el => ({
      display: el && el.id === "contents-wrap" ? "contents" : "block",
      visibility: "visible",
      opacity: "1",
      getPropertyValue: () => "",
    }),
    fetch: async () => ({status: 200, ok: true}),
    __galiaisBrowserHost: {
      postMessage(raw) { hostMessages.push(JSON.parse(raw)); },
    },
  };
  sandbox.window = sandbox;
  sandbox.globalThis = sandbox;
  return {
    sandbox,
    hostMessages,
    html,
    head,
    body,
    btn,
    email,
    select,
    qInput,
    getClickedCount: () => clickedCount,
    wasFormSubmitted: () => formSubmitted,
    MockNode,
  };
}

// 1. Test browser-page-runtime.js inside isolated VM
{
  const src = fs.readFileSync(path.join(runtimeDir, "browser-page-runtime.js"), "utf8");

  // Fail-closed: without injected nonce, runtime refuses to boot or expose __galiaisBrowserExec
  const unbooted = createMockDomSandbox();
  vm.runInNewContext(src, unbooted.sandbox);
  assert.equal(typeof unbooted.sandbox.__galiaisBrowserInit, "undefined");
  assert.equal(typeof unbooted.sandbox.__galiaisBrowserExec, "undefined");

  const env = createMockDomSandbox();
  const nonce = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
  const wrapped = `(function(__GALIAIS_INJECTED_NONCE__){\n${src}\n})(${JSON.stringify(nonce)});`;
  vm.runInNewContext(wrapped, env.sandbox);

  // Zero enumerable global leak and no hijackable global initializer
  assert.equal(typeof env.sandbox.__galiaisBrowserInit, "undefined");
  assert.ok(!Object.keys(env.sandbox).includes("__galiaisBrowserExec"));

  // Reject spoofed / empty nonce
  const badRes = JSON.parse(env.sandbox.__galiaisBrowserExec("wrong-nonce", "ax_snapshot", "{}"));
  assert.equal(badRes.ok, false);
  const emptyNonceRes = JSON.parse(env.sandbox.__galiaisBrowserExec("", "ax_snapshot", "{}"));
  assert.equal(emptyNonceRes.ok, false);

  // Full AX snapshot includes display:contents nested child + element_index action + incremental diff
  const snap1 = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "ax_snapshot", JSON.stringify({disableDiffing: true})));
  assert.equal(snap1.ok, true);
  assert.equal(snap1.diff, false);
  assert.ok(snap1.state.includes('button "Sign in"'));
  assert.ok(snap1.state.includes('textbox "Email address"'));
  assert.ok(snap1.state.includes('button "Inside Contents"'), "0x0 display:contents wrapper must not prune visible children");

  // Unchanged snapshot emits no-change diff
  const snap2 = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "ax_snapshot", "{}"));
  assert.equal(snap2.ok, true);
  assert.equal(snap2.diff, true);
  assert.ok(snap2.state.includes("no accessibility-tree changes"));

  // Click button via AX index 0
  const clickRes = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "act", JSON.stringify({action: "click", elementIndex: 0})));
  assert.equal(clickRes.ok, true);
  assert.equal(env.getClickedCount(), 1);

  // Type into textbox via placeholder + text WITHOUT text colliding with locator
  const typeByPh = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "act", JSON.stringify({
    action: "type",
    placeholder: "Email address",
    text: "hello@purr.dev",
  })));
  assert.equal(typeByPh.ok, true);
  assert.equal(env.email.value, "hello@purr.dev");

  // set_value + select_option by optionLabel
  const typeRes = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "act", JSON.stringify({action: "set_value", selector: "#email-input", value: "cat@purr.dev"})));
  assert.equal(typeRes.ok, true);
  assert.equal(env.email.value, "cat@purr.dev");

  const selRes = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "act", JSON.stringify({
    action: "select_option",
    selector: "#plan-select",
    optionLabel: "Pro Plan",
  })));
  assert.equal(selRes.ok, true);
  assert.equal(env.select.value, "pro");

  // Incremental diff sees updated textbox value
  const snap3 = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "ax_snapshot", "{}"));
  assert.equal(snap3.ok, true);
  assert.ok(snap3.state.includes("cat@purr.dev"));

  // Design Editor live draft + CSS injection sanitization + original-view toggle
  const designApply = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "apply_design_draft", JSON.stringify({
    draft: {
      id: "d1",
      selector: "#submit-btn",
      styles: {
        "background-color": "#7c3aed",
        "color": "red; } body { background: url(https://evil.test/x)",
        "behavior": "url(evil.htc)",
        "width": "expression(alert(1))",
      },
      originalText: "Sign in",
      editedText: "Continue",
    },
  })));
  assert.equal(designApply.ok, true);
  assert.equal(env.btn.textContent, "Continue");
  const styleNode = env.head.querySelector("#galiais-browser-design-draft-style");
  assert.ok(styleNode && styleNode.textContent.includes("background-color:#7c3aed !important"));
  assert.ok(!styleNode.textContent.includes("evil.test"));
  assert.ok(!styleNode.textContent.includes("expression("));
  assert.ok(!styleNode.textContent.includes("behavior:"));
  env.sandbox.__galiaisBrowserExec(nonce, "set_original_view", JSON.stringify({enabled: true}));
  assert.equal(env.btn.textContent, "Sign in");
  env.sandbox.__galiaisBrowserExec(nonce, "set_original_view", JSON.stringify({enabled: false}));
  assert.equal(env.btn.textContent, "Continue");

  // Pointer vs Touch deduplication & annotate_region never falls through to element_selected
  env.sandbox.__galiaisBrowserExec(nonce, "set_mode", JSON.stringify({mode: "annotate_region"}));
  const overlayHost = env.html.children.find(n => n.id === "galiais-browser-overlay-root");
  const interactionShield = overlayHost?._shadow?.children?.find(c => String(c.className).includes("shield"));
  assert.ok(interactionShield, "interaction shield must exist");
  assert.ok(!interactionShield._listeners.has("touchstart"), "must not double-bind touch* when PointerEvent exists");
  const beforeSelected = env.hostMessages.length;
  interactionShield.dispatchEvent(new env.sandbox.PointerEvent("pointerdown", {clientX: 10, clientY: 10}));
  interactionShield.dispatchEvent(new env.sandbox.PointerEvent("pointerup", {clientX: 90, clientY: 80}));
  const emitted = env.hostMessages.slice(beforeSelected).map(m => m.type);
  assert.deepEqual(emitted, ["region_selected"]);

  // WebMCP: imperative registerTool (including circular + BigInt output) + declarative form toolname
  let imperativeCalled = null;
  env.sandbox.navigator.modelContext.registerTool({
    name: "apply_coupon",
    description: "Apply coupon code",
    inputSchema: {type: "object", properties: {code: {type: "string"}}},
    execute: async args => {
      imperativeCalled = args;
      const out = {discount: 20, id: 42n};
      out.self = out;
      return out;
    },
  });
  const wmList = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "webmcp_list", "{}"));
  assert.equal(wmList.ok, true);
  const wmNames = wmList.tools.map(t => t.name);
  assert.ok(wmNames.includes("apply_coupon"));
  assert.ok(wmNames.includes("search_docs"));

  const callPending = JSON.parse(env.sandbox.__galiaisBrowserExec(nonce, "webmcp_call", JSON.stringify({
    _asyncId: "wm-1",
    name: "apply_coupon",
    arguments: {code: "PURR20"},
  })));
  assert.equal(callPending.pending, true);
  await new Promise(r => setTimeout(r, 20));
  assert.deepEqual(JSON.parse(JSON.stringify(imperativeCalled)), {code: "PURR20"});
  const wmReply = env.hostMessages.find(m => m.type === "async_result" && m.payload.id === "wm-1");
  assert.ok(wmReply && wmReply.payload.ok === true && wmReply.payload.data.result.discount === 20);
  assert.equal(wmReply.payload.data.result.id, "42");
  assert.equal(wmReply.payload.data.result.self, "[Circular]");

  // Declarative WebMCP form call
  env.sandbox.__galiaisBrowserExec(nonce, "webmcp_call", JSON.stringify({
    _asyncId: "wm-2",
    name: "search_docs",
    arguments: {q: "webmcp"},
  }));
  await new Promise(r => setTimeout(r, 20));
  assert.equal(env.qInput.value, "webmcp");
  assert.equal(env.wasFormSubmitted(), true);

  // Secret redaction in console & fetch telemetry (object headers, tuple-array headers, URL input)
  env.sandbox.console.error("Auth failed Bearer superSecretToken1234567890 sk-secretKey9876543210");
  await env.sandbox.fetch("https://demo.purrcat.dev/api", {
    method: "POST",
    headers: {Authorization: "Bearer superSecretToken1234567890", "X-Custom": "safe"},
  });
  await env.sandbox.fetch(new URL("https://demo.purrcat.dev/tuples"), {
    method: "GET",
    headers: [["Authorization", "Basic dXNlcjpwYXNzMTIzNDU="], ["Cookie", "sid=topsecret"], ["X-Safe", "yes"]],
  });
  const conMsg = env.hostMessages.find(m => m.type === "console");
  assert.ok(conMsg && !conMsg.payload.message.includes("superSecretToken") && !conMsg.payload.message.includes("secretKey"));
  const netMsgs = env.hostMessages.filter(m => m.type === "network");
  assert.equal(netMsgs.length, 2);
  assert.equal(netMsgs[0].payload.requestHeaders.Authorization, "[REDACTED]");
  assert.equal(netMsgs[0].payload.requestHeaders["X-Custom"], "safe");
  assert.equal(netMsgs[1].payload.url, "https://demo.purrcat.dev/tuples");
  assert.equal(netMsgs[1].payload.requestHeaders.Authorization, "[REDACTED]");
  assert.equal(netMsgs[1].payload.requestHeaders.Cookie, "[REDACTED]");
  assert.equal(netMsgs[1].payload.requestHeaders["X-Safe"], "yes");
}

// 2. Test MCP + host-control-server + CLI (`galiais browser ...`) end-to-end
{
  const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "purrcat-browser-test-"));
  const kernel = new PluginKernel({home: tmpHome});
  await kernel.boot();
  const calls = [];
  const fakeJpegB64 = Buffer.from([0xff, 0xd8, 0xff, 0xd9]).toString("base64");
  let releaseSlowNav = null;
  const ctl = await startPluginControlServer(kernel, {
    onInAppBrowser: async (domain, params) => {
      calls.push({domain, params});
      if (domain === "act" && params.action === "fail_demo") {
        return {ok: false, error: "element not found"};
      }
      if (domain === "navigate" && params.action === "goto" && params.url === "https://slow-dialog.example/") {
        await new Promise(resolve => { releaseSlowNav = resolve; });
        return {ok: true, domain, action: "goto", url: params.url};
      }
      if (domain === "observe" && params.action === "screenshot") {
        return {
          ok: true,
          tabId: "tab-1",
          bytes: 4,
          _mcpImageBase64: fakeJpegB64,
          _mcpMimeType: "image/jpeg",
        };
      }
      return {ok: true, domain, action: params.action, tabId: params.tabId || "tab-1"};
    },
  });

  try {
    const toolNames = HOST_CONTROL_MCP_TOOLS.map(t => t.name);
    for (const expected of [
      "galiais_browser_tabs",
      "galiais_browser_navigate",
      "galiais_browser_observe",
      "galiais_browser_act",
      "galiais_browser_eval",
    ]) {
      assert.ok(toolNames.includes(expected), `Missing MCP tool ${expected}`);
      assert.equal(isLocalOnlyToolName(expected), true, `${expected} must be restricted to local-only security policy`);
    }

    const env = {
      ...process.env,
      HOME: tmpHome,
      GALIAIS_PLUGIN_CTL_SOCKET: ctl.socketPath,
      GALIAIS_PLUGIN_CTL_TOKEN: ctl.token,
    };
    const mcp = createHostControlMcpHandler({env});

    // MCP screenshot returns inline image block + saved imagePath
    const shotResp = await mcp({
      jsonrpc: "2.0",
      id: 1,
      method: "tools/call",
      params: {name: "galiais_browser_observe", arguments: {action: "screenshot"}},
    });
    assert.equal(shotResp.result.isError, false);
    assert.equal(shotResp.result.content[0].type, "image");
    assert.equal(shotResp.result.content[0].mimeType, "image/jpeg");

    // MCP act routes cleanly to domain="act"
    const actResp = await mcp({
      jsonrpc: "2.0",
      id: 2,
      method: "tools/call",
      params: {name: "galiais_browser_act", arguments: {action: "click", elementIndex: 3}},
    });
    assert.equal(actResp.result.isError, false);
    assert.equal(calls.at(-1).domain, "act");
    assert.equal(calls.at(-1).params.elementIndex, 3);

    // MCP error propagation: logical {ok: false} MUST surface as isError: true
    const errResp = await mcp({
      jsonrpc: "2.0",
      id: 3,
      method: "tools/call",
      params: {name: "galiais_browser_act", arguments: {action: "fail_demo"}},
    });
    assert.equal(errResp.result.isError, true);

    // Deadlock prevention: handle_dialog & tabs(list) bypass the browser FIFO lock during blocked navigation
    const slowNavPromise = mcp({
      jsonrpc: "2.0",
      id: 4,
      method: "tools/call",
      params: {name: "galiais_browser_navigate", arguments: {action: "goto", url: "https://slow-dialog.example/"}},
    });
    await new Promise(r => setTimeout(r, 30));
    const dlgResp = await mcp({
      jsonrpc: "2.0",
      id: 5,
      method: "tools/call",
      params: {name: "galiais_browser_navigate", arguments: {action: "handle_dialog", accept: true}},
    });
    assert.equal(dlgResp.result.isError, false);
    const listResp = await mcp({
      jsonrpc: "2.0",
      id: 6,
      method: "tools/call",
      params: {name: "galiais_browser_tabs", arguments: {action: "list"}},
    });
    assert.equal(listResp.result.isError, false);
    releaseSlowNav?.();
    const slowDone = await slowNavPromise;
    assert.equal(slowDone.result.isError, false);

    // CLI `galiais browser navigate goto --url ...` + default action + non-zero exit on {ok: false}
    let cliOut = "";
    const origWrite = process.stdout.write.bind(process.stdout);
    process.stdout.write = chunk => { cliOut += String(chunk); return true; };
    try {
      const code = await runGaliaisCli(
        ["browser", "navigate", "goto", "--url", "http://localhost:5173"],
        env,
      );
      assert.equal(code, 0);
      const parsedCli = JSON.parse(cliOut);
      assert.equal(parsedCli.ok, true);
      assert.equal(parsedCli.domain, "navigate");
      assert.equal(parsedCli.action, "goto");

      cliOut = "";
      const tabsCode = await runGaliaisCli(["browser", "tabs"], env);
      assert.equal(tabsCode, 0);
      assert.equal(JSON.parse(cliOut).action, "list");

      cliOut = "";
      const failCode = await runGaliaisCli(["browser", "act", "fail_demo"], env);
      assert.equal(failCode, 1);
    } finally {
      process.stdout.write = origWrite;
    }
  } finally {
    await ctl.close();
    fs.rmSync(tmpHome, {recursive: true, force: true});
  }
}

// 3. Verify guest-mux auto-evicts browser/* reverse RPC on disconnect
{
  const muxSrc = fs.readFileSync(path.join(runtimeDir, "guest-mux.mjs"), "utf8");
  assert.ok(muxSrc.includes('method.startsWith("browser/")'), "guest-mux must auto-evict browser/* on disconnect");
}

console.log("IN_APP_BROWSER_TESTS_PASSED");
