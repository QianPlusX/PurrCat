// PurrCat In-App Browser Page Runtime (hardened & aligned with Codex App IAB runtime).
// Injected inside an anonymous wrapper IIFE that binds local `__GALIAIS_INJECTED_NONCE__`
// without exposing any hijackable global initializer to untrusted page scripts.
(function (root) {
  "use strict";
  var INJECTED_NONCE = typeof __GALIAIS_INJECTED_NONCE__ === "string" ? __GALIAIS_INJECTED_NONCE__ : "";
  if (INJECTED_NONCE.length < 16) return;
  if (root.__galiaisBrowserRuntimeLoaded) return;
  try {
    Object.defineProperty(root, "__galiaisBrowserRuntimeLoaded", {
      value: true,
      configurable: false,
      enumerable: false,
      writable: false,
    });
  } catch (_) {}

  var BRIDGE_NONCE = INJECTED_NONCE;
  var MAX_WEBMCP_TOOLS = 64;
  var MAX_WEBMCP_BYTES = 262144;
  var MAX_CONSOLE_TEXT = 4000;
  var SECRET_HEADER_RE = /^(authorization|proxy-authorization|cookie|set-cookie|x-api-key|api-key|x-auth-token|x-access-token|x-csrf-token|x-xsrf-token)$/i;
  var SECRET_VALUE_RE = /(Bearer\s+[A-Za-z0-9._~+/=-]{8,}|Basic\s+[A-Za-z0-9+/=]{8,}|sk-[A-Za-z0-9_-]{12,}|ghp_[A-Za-z0-9]{20,}|eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{6,})/g;

  var DESIGN_PROPS = [
    "color", "background-color", "font-family", "font-size", "font-weight",
    "line-height", "letter-spacing", "text-align", "border-width", "border-color",
    "border-radius", "opacity", "width", "height", "display", "flex-direction",
    "justify-content", "align-items", "gap", "row-gap", "column-gap",
    "padding-top", "padding-right", "padding-bottom", "padding-left",
    "margin-top", "margin-right", "margin-bottom", "margin-left"
  ];
  var DESIGN_PROPS_SET = new Set(DESIGN_PROPS);

  function redactString(raw) {
    var s;
    try { s = String(raw == null ? "" : raw); } catch (_) { s = "[Unprintable]"; }
    return s.replace(SECRET_VALUE_RE, "[REDACTED]");
  }

  function safeTruncate(raw, limit) {
    var clean = redactString(raw);
    return clean.length > limit ? clean.slice(0, limit) + "…" : clean;
  }

  function safeJsonStringify(obj) {
    var seen = new WeakSet();
    return JSON.stringify(obj, function (_k, v) {
      if (typeof v === "bigint") return v.toString();
      if (v instanceof Error) return { name: v.name, message: v.message, stack: v.stack || "" };
      if (v && typeof v === "object") {
        if (seen.has(v)) return "[Circular]";
        seen.add(v);
      }
      return v;
    });
  }

  function emitHost(type, payload) {
    try {
      var bridge = root.__galiaisBrowserHost;
      if (!bridge || typeof bridge.postMessage !== "function") return;
      bridge.postMessage(safeJsonStringify({
        nonce: BRIDGE_NONCE,
        type: String(type || ""),
        payload: payload == null ? {} : payload,
      }));
    } catch (_) {}
  }

  function cssEscapeIdent(val) {
    var s = String(val || "");
    if (typeof CSS !== "undefined" && typeof CSS.escape === "function") return CSS.escape(s);
    return s.replace(/([^a-zA-Z0-9_-])/g, "\\$1");
  }

  function cssEscapeAttr(val) {
    return String(val || "")
      .replace(/\\/g, "\\\\")
      .replace(/"/g, '\\"')
      .replace(/\n/g, "\\a ")
      .replace(/\r/g, "");
  }

  var state = {
    mode: "browse",
    showMarkers: true,
    originalView: false,
    agentControlling: false,
    markers: [],
    designDrafts: {},
    axElementMap: new Map(),
    axLastSnapshot: null,
    axSnapshotSeq: 0,
    dragStart: null,
    dragCurrent: null,
    webMcpTools: new Map(),
    hoveredEl: null,
    selectedDesignEl: null,
  };

  var overlayHost = null;
  var overlayShadow = null;
  var hoverBox = null;
  var hoverTooltip = null;
  var regionBox = null;
  var markersLayer = null;
  var cursorEl = null;
  var interactionShield = null;
  var designStyleEl = null;

  function ensureOverlay() {
    if (overlayShadow && overlayHost && overlayHost.isConnected) return overlayShadow;
    if (!document.documentElement) return null;
    if (overlayHost && !overlayHost.isConnected) {
      document.documentElement.appendChild(overlayHost);
      return overlayShadow;
    }
    overlayHost = document.createElement("div");
    overlayHost.id = "galiais-browser-overlay-root";
    overlayHost.setAttribute("data-galiais-internal", "1");
    overlayHost.style.cssText =
      "position:fixed;inset:0;z-index:2147483647;pointer-events:none;contain:layout style;";
    overlayShadow = overlayHost.attachShadow({ mode: "closed" });

    var style = document.createElement("style");
    style.textContent = [
      ":host{all:initial;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;}",
      ".shield{position:fixed;inset:0;pointer-events:none;background:transparent;}",
      ".shield.active{pointer-events:auto;touch-action:none;cursor:crosshair;}",
      ".hover-box{position:fixed;display:none;pointer-events:none;border:2px solid #2563eb;background:rgba(37,99,235,0.10);border-radius:4px;box-sizing:border-box;transition:all 40ms ease-out;}",
      ".hover-box.design{border-color:#9333ea;background:rgba(147,51,234,0.10);}",
      ".tooltip{position:fixed;display:none;pointer-events:none;background:#0f172a;color:#f8fafc;font-size:11px;line-height:1.3;padding:3px 7px;border-radius:6px;white-space:nowrap;max-width:80vw;overflow:hidden;text-overflow:ellipsis;box-shadow:0 4px 12px rgba(0,0,0,0.28);}",
      ".region-box{position:fixed;display:none;pointer-events:none;border:2px dashed #2563eb;background:rgba(37,99,235,0.14);border-radius:6px;box-sizing:border-box;}",
      ".markers{position:fixed;inset:0;pointer-events:none;}",
      ".marker{position:fixed;width:24px;height:24px;margin-left:-12px;margin-top:-12px;border-radius:999px;background:#2563eb;color:#fff;font-size:11px;font-weight:700;display:flex;align-items:center;justify-content:center;box-shadow:0 2px 8px rgba(0,0,0,0.32);border:2px solid #fff;pointer-events:auto;cursor:pointer;user-select:none;}",
      ".marker.design{background:#9333ea;}",
      ".marker.region{background:#0284c7;}",
      ".marker-outline{position:fixed;pointer-events:none;border:1.5px solid rgba(37,99,235,0.7);background:rgba(37,99,235,0.06);border-radius:4px;box-sizing:border-box;}",
      ".agent-cursor{position:fixed;display:none;pointer-events:none;width:18px;height:18px;margin-left:-9px;margin-top:-9px;border-radius:999px;background:rgba(37,99,235,0.25);border:2.5px solid #2563eb;box-shadow:0 0 0 4px rgba(37,99,235,0.14);transition:left 160ms ease-out,top 160ms ease-out,transform 120ms ease-out;}",
      ".agent-cursor.pulse{transform:scale(1.45);background:rgba(37,99,235,0.45);}",
    ].join("");
    overlayShadow.appendChild(style);

    interactionShield = document.createElement("div");
    interactionShield.className = "shield";
    hoverBox = document.createElement("div");
    hoverBox.className = "hover-box";
    hoverTooltip = document.createElement("div");
    hoverTooltip.className = "tooltip";
    regionBox = document.createElement("div");
    regionBox.className = "region-box";
    markersLayer = document.createElement("div");
    markersLayer.className = "markers";
    cursorEl = document.createElement("div");
    cursorEl.className = "agent-cursor";

    overlayShadow.appendChild(interactionShield);
    overlayShadow.appendChild(hoverBox);
    overlayShadow.appendChild(regionBox);
    overlayShadow.appendChild(markersLayer);
    overlayShadow.appendChild(hoverTooltip);
    overlayShadow.appendChild(cursorEl);
    document.documentElement.appendChild(overlayHost);
    return overlayShadow;
  }

  function isInternalNode(node) {
    if (!node || node === document || node === window) return false;
    if (node === overlayHost || node === designStyleEl) return true;
    try { return !!(node.closest && node.closest("[data-galiais-internal='1']")); } catch (_) { return false; }
  }

  function buildSelector(el) {
    if (!el || el.nodeType !== 1) return "";
    if (el.id) {
      var byId = "#" + cssEscapeIdent(el.id);
      try { if (document.querySelectorAll(byId).length === 1) return byId; } catch (_) {}
    }
    var testAttr = el.hasAttribute("data-testid") ? "data-testid" : (el.hasAttribute("data-test-id") ? "data-test-id" : null);
    if (testAttr) {
      var tid = el.getAttribute(testAttr);
      if (tid) {
        var byTest = "[" + testAttr + '="' + cssEscapeAttr(tid) + '"]';
        try { if (document.querySelectorAll(byTest).length === 1) return byTest; } catch (_) {}
      }
    }
    var parts = [];
    var cur = el;
    var depth = 0;
    while (cur && cur.nodeType === 1 && depth < 7) {
      var tag = cur.tagName.toLowerCase();
      if (tag === "html" || tag === "body") { parts.unshift(tag); break; }
      var seg = tag;
      if (cur.id) { seg = "#" + cssEscapeIdent(cur.id); parts.unshift(seg); break; }
      var classes = typeof cur.className === "string"
        ? cur.className.trim().split(/\s+/).filter(function (c) { return c && c.length < 40 && !/^(hover|focus|active)/.test(c); }).slice(0, 2)
        : [];
      if (classes.length) seg += "." + classes.map(cssEscapeIdent).join(".");
      var parent = cur.parentElement;
      if (parent) {
        var siblings = Array.prototype.filter.call(parent.children, function (c) { return c.tagName === cur.tagName; });
        if (siblings.length > 1) seg += ":nth-of-type(" + (siblings.indexOf(cur) + 1) + ")";
      }
      parts.unshift(seg);
      var candidate = parts.join(" > ");
      try { if (document.querySelectorAll(candidate).length === 1) return candidate; } catch (_) {}
      cur = parent;
      depth++;
    }
    return parts.join(" > ");
  }

  function buildElementPath(el) {
    var parts = [];
    var cur = el;
    while (cur && cur.nodeType === 1 && parts.length < 12) {
      var tag = cur.tagName.toLowerCase();
      var label = tag;
      if (cur.id) label += "#" + cur.id;
      else if (typeof cur.className === "string" && cur.className.trim()) {
        label += "." + cur.className.trim().split(/\s+/).slice(0, 2).join(".");
      }
      parts.unshift(label);
      if (tag === "body") break;
      cur = cur.parentElement;
    }
    return parts.join(" > ");
  }

  function inferRole(el) {
    if (!el || el.nodeType !== 1) return "";
    var explicit = el.getAttribute("role");
    if (explicit) return explicit.trim().toLowerCase();
    var tag = el.tagName.toLowerCase();
    if (tag === "a" && el.hasAttribute("href")) return "link";
    if (tag === "button") return "button";
    if (tag === "input") {
      var t = (el.getAttribute("type") || "text").toLowerCase();
      if (t === "checkbox") return "checkbox";
      if (t === "radio") return "radio";
      if (t === "submit" || t === "button" || t === "reset") return "button";
      if (t === "search") return "searchbox";
      return "textbox";
    }
    if (tag === "textarea") return "textbox";
    if (tag === "select") return "combobox";
    if (tag === "img") return "img";
    if (/^h[1-6]$/.test(tag)) return "heading";
    if (tag === "nav") return "navigation";
    if (tag === "main") return "main";
    if (tag === "form") return "form";
    if (tag === "table") return "table";
    return tag;
  }

  function accessibleName(el) {
    if (!el || el.nodeType !== 1) return "";
    var aria = el.getAttribute("aria-label");
    if (aria && aria.trim()) return aria.trim().slice(0, 140);
    var labelledBy = el.getAttribute("aria-labelledby");
    if (labelledBy) {
      var ref = document.getElementById(labelledBy.trim().split(/\s+/)[0]);
      if (ref && ref.textContent) return ref.textContent.trim().slice(0, 140);
    }
    var alt = el.getAttribute("alt") || el.getAttribute("title") || el.getAttribute("placeholder");
    if (alt && alt.trim()) return alt.trim().slice(0, 140);
    if (el.id) {
      try {
        var lbl = document.querySelector('label[for="' + cssEscapeAttr(el.id) + '"]');
        if (lbl && lbl.textContent) return lbl.textContent.trim().slice(0, 140);
      } catch (_) {}
    }
    var txt = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
    return txt.slice(0, 140);
  }

  function readComputedDesignStyles(el) {
    var out = {};
    try {
      var cs = root.getComputedStyle(el);
      for (var i = 0; i < DESIGN_PROPS.length; i++) {
        out[DESIGN_PROPS[i]] = cs.getPropertyValue(DESIGN_PROPS[i]) || "";
      }
    } catch (_) {}
    return out;
  }

  function detectFrameworkHint(el) {
    try {
      var keys = Object.keys(el || {});
      for (var i = 0; i < keys.length; i++) {
        if (keys[i].indexOf("__reactFiber$") === 0 || keys[i].indexOf("__reactProps$") === 0) {
          var cur = el[keys[i]];
          var hops = 0;
          while (cur && hops < 12) {
            if (cur.type && typeof cur.type === "function" && cur.type.name) {
              var src = cur._debugSource;
              return src && src.fileName
                ? cur.type.name + " (" + src.fileName + ":" + (src.lineNumber || "") + ")"
                : "React<" + cur.type.name + ">";
            }
            cur = cur.return;
            hops++;
          }
        }
        if (keys[i] === "__vueParentComponent" && el[keys[i]] && el[keys[i]].type) {
          return "Vue<" + (el[keys[i]].type.name || el[keys[i]].type.__name || "Component") + ">";
        }
      }
    } catch (_) {}
    return "";
  }

  function describeElement(el, pointX, pointY) {
    var rect = el.getBoundingClientRect();
    var vw = Math.max(1, root.innerWidth || 1);
    var vh = Math.max(1, root.innerHeight || 1);
    var px = typeof pointX === "number" ? pointX : rect.left + rect.width / 2;
    var py = typeof pointY === "number" ? pointY : rect.top + rect.height / 2;
    var directText = "";
    for (var i = 0; i < el.childNodes.length; i++) {
      if (el.childNodes[i].nodeType === 3) directText += el.childNodes[i].nodeValue || "";
    }
    directText = directText.replace(/\s+/g, " ").trim();
    var nearbyText = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim().slice(0, 240);
    return {
      tag: el.tagName.toLowerCase(),
      id: el.id || "",
      classes: typeof el.className === "string" ? el.className.trim() : "",
      selector: buildSelector(el),
      elementPath: buildElementPath(el),
      role: inferRole(el),
      name: accessibleName(el),
      immediateText: directText.slice(0, 300),
      nearbyText: nearbyText,
      frameworkHint: detectFrameworkHint(el),
      pageUrl: String(location.href || ""),
      title: String(document.title || ""),
      rect: { x: Math.round(rect.left), y: Math.round(rect.top), width: Math.round(rect.width), height: Math.round(rect.height) },
      point: { x: Math.round(px), y: Math.round(py), xPercent: Math.round((px / vw) * 1000) / 10, yPercent: Math.round((py / vh) * 1000) / 10 },
      viewport: { width: vw, height: vh },
      computedStyles: readComputedDesignStyles(el),
      canEditText: el.children.length === 0 && !/^(img|svg|video|audio|canvas|iframe|input|select|textarea)$/i.test(el.tagName),
    };
  }

  function elementAtPoint(x, y) {
    if (overlayHost) overlayHost.style.visibility = "hidden";
    var target = null;
    try {
      target = document.elementFromPoint(x, y);
      var hops = 0;
      while (target && target.shadowRoot && typeof target.shadowRoot.elementFromPoint === "function" && hops < 6) {
        var deeper = target.shadowRoot.elementFromPoint(x, y);
        if (!deeper || deeper === target) break;
        target = deeper;
        hops++;
      }
    } catch (_) {}
    if (overlayHost) overlayHost.style.visibility = "";
    if (!target || isInternalNode(target)) return null;
    return target;
  }

  function showHover(el) {
    ensureOverlay();
    if (!hoverBox || !hoverTooltip) return;
    if (!el || !el.isConnected) {
      hoverBox.style.display = "none";
      hoverTooltip.style.display = "none";
      state.hoveredEl = null;
      return;
    }
    state.hoveredEl = el;
    var r = el.getBoundingClientRect();
    hoverBox.className = state.mode === "design" ? "hover-box design" : "hover-box";
    hoverBox.style.display = "block";
    hoverBox.style.left = r.left + "px";
    hoverBox.style.top = r.top + "px";
    hoverBox.style.width = Math.max(2, r.width) + "px";
    hoverBox.style.height = Math.max(2, r.height) + "px";

    var tag = el.tagName.toLowerCase();
    var idPart = el.id ? "#" + el.id : "";
    var cls = typeof el.className === "string" && el.className.trim()
      ? "." + el.className.trim().split(/\s+/).slice(0, 2).join(".")
      : "";
    hoverTooltip.textContent = tag + idPart + cls + " · " + Math.round(r.width) + "×" + Math.round(r.height);
    hoverTooltip.style.display = "block";
    var topY = r.top >= 28 ? r.top - 24 : Math.min((root.innerHeight || 600) - 28, r.bottom + 6);
    hoverTooltip.style.left = Math.max(6, Math.min((root.innerWidth || 360) - 180, r.left)) + "px";
    hoverTooltip.style.top = Math.max(4, topY) + "px";
  }

  function renderMarkers() {
    ensureOverlay();
    if (!markersLayer) return;
    markersLayer.textContent = "";
    if (!state.showMarkers || state.originalView) return;
    var list = state.markers || [];
    for (var i = 0; i < list.length; i++) {
      (function (m) {
        var left = 0;
        var top = 0;
        var rect = m.rect || null;
        if (m.selector) {
          try {
            var node = document.querySelector(m.selector);
            if (node && node.isConnected) {
              var nr = node.getBoundingClientRect();
              rect = { x: nr.left, y: nr.top, width: nr.width, height: nr.height };
            }
          } catch (_) {}
        }
        if (rect && (rect.width > 0 || rect.height > 0)) {
          left = rect.x + Math.min(rect.width, 16);
          top = rect.y + Math.min(rect.height, 16);
          var box = document.createElement("div");
          box.className = "marker-outline";
          box.style.left = rect.x + "px";
          box.style.top = rect.y + "px";
          box.style.width = Math.max(2, rect.width) + "px";
          box.style.height = Math.max(2, rect.height) + "px";
          markersLayer.appendChild(box);
        } else if (typeof m.xPercent === "number" && typeof m.yPercent === "number") {
          left = ((root.innerWidth || 360) * m.xPercent) / 100;
          top = ((root.innerHeight || 640) * m.yPercent) / 100;
        }
        var pin = document.createElement("div");
        pin.className = "marker" + (m.kind === "design" ? " design" : m.kind === "region" ? " region" : "");
        pin.textContent = String(m.number || (i + 1));
        pin.style.left = Math.max(14, Math.min((root.innerWidth || 360) - 14, left)) + "px";
        pin.style.top = Math.max(14, Math.min((root.innerHeight || 640) - 14, top)) + "px";
        pin.addEventListener("click", function (ev) {
          ev.preventDefault();
          ev.stopPropagation();
          emitHost("marker_clicked", { id: m.id, kind: m.kind });
        });
        markersLayer.appendChild(pin);
      })(list[i]);
    }
  }

  function isSafeCssSelector(sel) {
    if (typeof sel !== "string") return false;
    var s = sel.trim();
    if (!s || s.length > 512) return false;
    if (/[{};\n\r]|\/\*|\*\//.test(s)) return false;
    try { document.querySelector(s); return true; } catch (_) { return false; }
  }

  function sanitizeCssValue(raw) {
    var v = String(raw == null ? "" : raw)
      .replace(/\/\*[\s\S]*?\*\//g, "")
      .replace(/!important/gi, "")
      .replace(/[\r\n;{}]/g, "")
      .trim();
    if (!v || v.length > 200) return "";
    if (/(?:url|expression|image-set|@import)\s*\(/i.test(v)) return "";
    return v;
  }

  function refreshDesignStyleSheet() {
    var parent = document.head || document.documentElement;
    if (!parent) return;
    if (!designStyleEl) {
      designStyleEl = document.createElement("style");
      designStyleEl.id = "galiais-browser-design-draft-style";
      designStyleEl.setAttribute("data-galiais-internal", "1");
      parent.appendChild(designStyleEl);
    } else if (!designStyleEl.isConnected) {
      parent.appendChild(designStyleEl);
    }
    var keys = Object.keys(state.designDrafts);
    if (state.originalView) {
      designStyleEl.textContent = "";
      for (var j = 0; j < keys.length; j++) {
        var origDraft = state.designDrafts[keys[j]];
        if (origDraft && isSafeCssSelector(origDraft.selector) && typeof origDraft.originalText === "string") {
          try {
            var elOrig = document.querySelector(origDraft.selector);
            if (elOrig && elOrig.getAttribute("data-galiais-original-text") != null) {
              elOrig.textContent = elOrig.getAttribute("data-galiais-original-text");
            }
          } catch (_) {}
        }
      }
      return;
    }
    var rules = [];
    for (var i = 0; i < keys.length; i++) {
      var d = state.designDrafts[keys[i]];
      if (!d || !isSafeCssSelector(d.selector)) continue;
      var decls = [];
      var styles = d.styles || {};
      var propKeys = Object.keys(styles);
      for (var p = 0; p < propKeys.length; p++) {
        var prop = String(propKeys[p] || "").trim().toLowerCase();
        if (!DESIGN_PROPS_SET.has(prop)) continue;
        var cleanVal = sanitizeCssValue(styles[propKeys[p]]);
        if (cleanVal) decls.push(prop + ":" + cleanVal + " !important");
      }
      if (decls.length) rules.push(d.selector.trim() + "{" + decls.join(";") + ";}");
      if (typeof d.editedText === "string") {
        try {
          var targetEl = document.querySelector(d.selector);
          if (targetEl) {
            if (targetEl.getAttribute("data-galiais-original-text") == null) {
              targetEl.setAttribute("data-galiais-original-text", targetEl.textContent || "");
            }
            if (targetEl.textContent !== d.editedText) targetEl.textContent = d.editedText;
          }
        } catch (_) {}
      }
    }
    designStyleEl.textContent = rules.join("\n");
  }

  function applyDesignDraft(draft) {
    if (!draft || !draft.id) return { ok: false, error: "missing draft id" };
    state.designDrafts[draft.id] = draft;
    refreshDesignStyleSheet();
    renderMarkers();
    return { ok: true, count: Object.keys(state.designDrafts).length };
  }

  function removeDesignDraft(draftId) {
    var existing = state.designDrafts[draftId];
    if (existing && isSafeCssSelector(existing.selector)) {
      try {
        var el = document.querySelector(existing.selector);
        if (el && el.getAttribute("data-galiais-original-text") != null) {
          el.textContent = el.getAttribute("data-galiais-original-text");
          el.removeAttribute("data-galiais-original-text");
        }
      } catch (_) {}
    }
    delete state.designDrafts[draftId];
    refreshDesignStyleSheet();
    renderMarkers();
    return { ok: true, count: Object.keys(state.designDrafts).length };
  }

  function clearAllDesignDrafts() {
    var keys = Object.keys(state.designDrafts);
    for (var i = 0; i < keys.length; i++) removeDesignDraft(keys[i]);
    return { ok: true };
  }

  function setInteractionMode(mode) {
    ensureOverlay();
    state.mode = mode || "browse";
    var shieldActive = !state.agentControlling &&
      (state.mode === "annotate_element" || state.mode === "annotate_region" || state.mode === "design");
    if (interactionShield) interactionShield.className = shieldActive ? "shield active" : "shield";
    if (!shieldActive) {
      showHover(null);
      if (regionBox) regionBox.style.display = "none";
      state.dragStart = null;
      state.dragCurrent = null;
    }
    return { ok: true, mode: state.mode };
  }

  function bindOverlayInteractions() {
    ensureOverlay();
    if (!interactionShield || interactionShield.__galiaisBound) return;
    interactionShield.__galiaisBound = true;

    function ptFromEvent(ev) {
      if (ev.touches && ev.touches.length) return { x: ev.touches[0].clientX, y: ev.touches[0].clientY };
      if (ev.changedTouches && ev.changedTouches.length) return { x: ev.changedTouches[0].clientX, y: ev.changedTouches[0].clientY };
      return { x: ev.clientX || 0, y: ev.clientY || 0 };
    }

    function updateRegionRect() {
      if (!regionBox || !state.dragStart || !state.dragCurrent) return;
      var x1 = Math.min(state.dragStart.x, state.dragCurrent.x);
      var y1 = Math.min(state.dragStart.y, state.dragCurrent.y);
      var w = Math.abs(state.dragCurrent.x - state.dragStart.x);
      var h = Math.abs(state.dragCurrent.y - state.dragStart.y);
      regionBox.style.display = "block";
      regionBox.style.left = x1 + "px";
      regionBox.style.top = y1 + "px";
      regionBox.style.width = Math.max(4, w) + "px";
      regionBox.style.height = Math.max(4, h) + "px";
    }

    function cancelDrag() {
      state.dragStart = null;
      state.dragCurrent = null;
      if (regionBox) regionBox.style.display = "none";
      showHover(null);
    }

    function onStart(ev) {
      if (state.agentControlling || state.mode === "browse" || state.mode === "paused") return;
      ev.preventDefault();
      ev.stopPropagation();
      var pt = ptFromEvent(ev);
      if (state.mode === "annotate_region") {
        state.dragStart = pt;
        state.dragCurrent = pt;
        updateRegionRect();
      } else {
        showHover(elementAtPoint(pt.x, pt.y));
      }
    }

    function onMove(ev) {
      if (state.agentControlling) return;
      if (state.mode === "annotate_region") {
        if (!state.dragStart) return;
        ev.preventDefault();
        state.dragCurrent = ptFromEvent(ev);
        updateRegionRect();
      } else if (state.mode === "annotate_element" || state.mode === "design") {
        var pt = ptFromEvent(ev);
        showHover(elementAtPoint(pt.x, pt.y));
      }
    }

    function onEnd(ev) {
      if (state.agentControlling || state.mode === "browse" || state.mode === "paused") return;
      ev.preventDefault();
      ev.stopPropagation();
      var pt = ptFromEvent(ev);
      if (state.mode === "annotate_region") {
        if (!state.dragStart) return;
        var endPt = state.dragCurrent || pt;
        var rx = Math.min(state.dragStart.x, endPt.x);
        var ry = Math.min(state.dragStart.y, endPt.y);
        var rw = Math.max(12, Math.abs(endPt.x - state.dragStart.x));
        var rh = Math.max(12, Math.abs(endPt.y - state.dragStart.y));
        cancelDrag();
        var centerEl = elementAtPoint(rx + rw / 2, ry + rh / 2);
        var vw = Math.max(1, root.innerWidth || 1);
        var vh = Math.max(1, root.innerHeight || 1);
        emitHost("region_selected", {
          kind: "region",
          pageUrl: String(location.href || ""),
          title: String(document.title || ""),
          rect: { x: Math.round(rx), y: Math.round(ry), width: Math.round(rw), height: Math.round(rh) },
          point: {
            x: Math.round(rx + rw / 2),
            y: Math.round(ry + rh / 2),
            xPercent: Math.round(((rx + rw / 2) / vw) * 1000) / 10,
            yPercent: Math.round(((ry + rh / 2) / vh) * 1000) / 10,
          },
          viewport: { width: vw, height: vh },
          selector: centerEl ? buildSelector(centerEl) : "",
          elementPath: centerEl ? buildElementPath(centerEl) : "",
          nearbyText: centerEl ? (centerEl.innerText || centerEl.textContent || "").replace(/\s+/g, " ").trim().slice(0, 200) : "",
        });
        return;
      }
      var target = elementAtPoint(pt.x, pt.y) || state.hoveredEl;
      if (target) {
        var info = describeElement(target, pt.x, pt.y);
        if (state.mode === "design") {
          state.selectedDesignEl = target;
          emitHost("design_element_selected", info);
        } else {
          emitHost("element_selected", info);
        }
      }
    }

    if (typeof root.PointerEvent !== "undefined") {
      interactionShield.addEventListener("pointerdown", onStart, { passive: false });
      interactionShield.addEventListener("pointermove", onMove, { passive: false });
      interactionShield.addEventListener("pointerup", onEnd, { passive: false });
      interactionShield.addEventListener("pointercancel", cancelDrag, { passive: true });
    } else {
      interactionShield.addEventListener("touchstart", onStart, { passive: false });
      interactionShield.addEventListener("touchmove", onMove, { passive: false });
      interactionShield.addEventListener("touchend", onEnd, { passive: false });
      interactionShield.addEventListener("touchcancel", cancelDrag, { passive: true });
    }
  }

  function captureTextSelection() {
    var sel = root.getSelection ? root.getSelection() : null;
    if (!sel || sel.rangeCount === 0 || sel.isCollapsed) return { ok: false, error: "当前页面没有选中的文本" };
    var selectedText = String(sel.toString() || "").trim();
    if (!selectedText) return { ok: false, error: "当前页面没有选中的文本" };
    var range = sel.getRangeAt(0);
    var rect = range.getBoundingClientRect();
    var container = range.commonAncestorContainer;
    var el = container && container.nodeType === 1 ? container : container && container.parentElement;
    var vw = Math.max(1, root.innerWidth || 1);
    var vh = Math.max(1, root.innerHeight || 1);
    return {
      ok: true,
      kind: "text",
      selectedText: selectedText.slice(0, 4000),
      pageUrl: String(location.href || ""),
      title: String(document.title || ""),
      selector: el ? buildSelector(el) : "",
      elementPath: el ? buildElementPath(el) : "",
      nearbyText: el ? (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim().slice(0, 240) : selectedText.slice(0, 240),
      rect: { x: Math.round(rect.left), y: Math.round(rect.top), width: Math.round(rect.width), height: Math.round(rect.height) },
      point: {
        x: Math.round(rect.left + rect.width / 2),
        y: Math.round(rect.top + rect.height / 2),
        xPercent: Math.round(((rect.left + rect.width / 2) / vw) * 1000) / 10,
        yPercent: Math.round(((rect.top + rect.height / 2) / vh) * 1000) / 10,
      },
      viewport: { width: vw, height: vh },
    };
  }

  var cursorHideTimer = null;
  function showAgentCursor(x, y, pulse) {
    ensureOverlay();
    if (!cursorEl) return;
    cursorEl.style.display = "block";
    cursorEl.style.left = x + "px";
    cursorEl.style.top = y + "px";
    cursorEl.className = pulse ? "agent-cursor pulse" : "agent-cursor";
    if (pulse) setTimeout(function () { if (cursorEl) cursorEl.className = "agent-cursor"; }, 180);
    if (cursorHideTimer) clearTimeout(cursorHideTimer);
    cursorHideTimer = setTimeout(function () { if (cursorEl && !state.agentControlling) cursorEl.style.display = "none"; }, 3500);
  }

  // ---- AX Tree (no pruning of display:contents / 0x0 portal wrappers) ----
  function shouldSkipSubtree(el) {
    if (!el || el.nodeType !== 1 || isInternalNode(el)) return true;
    if (el.hidden || el.getAttribute("aria-hidden") === "true") return true;
    try {
      var cs = root.getComputedStyle(el);
      if (cs.display === "none") return true;
    } catch (_) {}
    return false;
  }

  function isRenderableNode(el) {
    try {
      var cs = root.getComputedStyle(el);
      if (cs.visibility === "hidden" || parseFloat(cs.opacity) === 0) return false;
      if (cs.display === "contents") return true;
    } catch (_) {}
    var r = el.getBoundingClientRect();
    return r.width > 0 || r.height > 0;
  }

  function isSemanticAxNode(el) {
    var tag = el.tagName.toLowerCase();
    if (/^(a|button|input|textarea|select|option|summary|details|h1|h2|h3|h4|h5|h6|nav|main|header|footer|aside|form|table|th|td|img|video|audio|dialog|label)$/.test(tag)) {
      return true;
    }
    if (el.getAttribute("role")) return true;
    if (el.getAttribute("contenteditable") === "true") return true;
    if (el.tabIndex >= 0 || typeof el.onclick === "function") return true;
    return false;
  }

  function buildAxSnapshot(options) {
    options = options || {};
    var disableDiffing = options.disableDiffing === true;
    var maxNodes = Math.min(400, Math.max(20, Number(options.maxNodes) || 180));
    state.axElementMap.clear();
    var lines = [];
    var currentMap = new Map();
    var sigCounts = Object.create(null);
    var idx = 0;

    function walk(node, depth) {
      if (!node || idx >= maxNodes || depth > 20) return;
      if (node.nodeType !== 1 || shouldSkipSubtree(node)) return;
      if (isSemanticAxNode(node) && isRenderableNode(node)) {
        var role = inferRole(node);
        var name = accessibleName(node).replace(/\n+/g, " ");
        var val = "";
        if ("value" in node && node.value != null && !/^(button|submit|reset)$/i.test(node.type || "")) {
          val = (node.type || "").toLowerCase() === "password" ? "***" : String(node.value).slice(0, 80);
        }
        var attrs = [];
        if (node.disabled || node.getAttribute("aria-disabled") === "true") attrs.push("disabled");
        if (node.checked || node.getAttribute("aria-checked") === "true") attrs.push("checked");
        if (node.getAttribute("aria-expanded") === "true") attrs.push("expanded");
        if (node === document.activeElement) attrs.push("focused");
        var href = node.tagName.toLowerCase() === "a" ? (node.getAttribute("href") || "").slice(0, 100) : "";
        var curIdx = idx++;
        state.axElementMap.set(curIdx, node);
        var indent = new Array(Math.min(depth, 6) + 1).join("  ");
        var line = indent + "[" + curIdx + "] " + role +
          (name ? ' "' + name + '"' : "") +
          (val ? ' value="' + val + '"' : "") +
          (href ? ' href="' + href + '"' : "") +
          (attrs.length ? " (" + attrs.join(", ") + ")" : "");
        var baseSig = buildSelector(node) + "|" + role;
        var dup = (sigCounts[baseSig] || 0);
        sigCounts[baseSig] = dup + 1;
        currentMap.set(baseSig + "#" + dup, line);
        lines.push(line);
      }
      if (node.shadowRoot) {
        for (var s = 0; s < node.shadowRoot.childNodes.length; s++) walk(node.shadowRoot.childNodes[s], depth + 1);
      }
      for (var i = 0; i < node.children.length; i++) walk(node.children[i], depth + 1);
    }

    if (document.body) walk(document.body, 0);
    state.axSnapshotSeq += 1;
    var snapshotId = "ax-" + state.axSnapshotSeq;
    var header = "URL: " + String(location.href || "") + "\nTitle: " + String(document.title || "") +
      "\nViewport: " + (root.innerWidth || 0) + "x" + (root.innerHeight || 0) +
      " Scroll: (" + Math.round(root.scrollX || 0) + ", " + Math.round(root.scrollY || 0) + ")";

    var isDiff = !disableDiffing && state.axLastSnapshot != null;
    var bodyText = "";
    if (isDiff) {
      var prev = state.axLastSnapshot;
      var diffLines = [];
      currentMap.forEach(function (line, k) {
        if (!prev.has(k)) diffLines.push("+ " + line.trim());
        else if (prev.get(k) !== line) diffLines.push("~ " + line.trim());
      });
      prev.forEach(function (line, k) {
        if (!currentMap.has(k)) diffLines.push("- " + line.trim());
      });
      if (diffLines.length === 0) bodyText = "(no accessibility-tree changes since previous snapshot)";
      else if (diffLines.length > lines.length * 0.75) { isDiff = false; bodyText = lines.join("\n"); }
      else bodyText = diffLines.join("\n");
    } else {
      bodyText = lines.join("\n");
    }
    state.axLastSnapshot = currentMap;
    return {
      ok: true, snapshotId: snapshotId, diff: isDiff, elementCount: idx,
      url: String(location.href || ""), title: String(document.title || ""),
      state: header + "\n\n" + (bodyText || "(empty page)"),
    };
  }

  // ---- Playwright-style Element Resolution & Actions ----
  function resolveTargetElement(params, opts) {
    params = params || {};
    opts = opts || {};
    if (typeof params.elementIndex === "number" || typeof params.element_index === "number") {
      var idx = typeof params.elementIndex === "number" ? params.elementIndex : params.element_index;
      var mapped = state.axElementMap.get(idx);
      if (mapped && mapped.isConnected) return mapped;
      throw new Error("AX element_index " + idx + " 已失效，请先刷新 ax_snapshot");
    }
    if (params.selector) {
      var found = null;
      try { found = document.querySelector(String(params.selector)); } catch (e) { throw new Error("CSS 选择器无效：" + params.selector); }
      if (found) return found;
      throw new Error("未找到匹配选择器元素：" + params.selector);
    }
    if (params.testId || params.test_id) {
      var tid = cssEscapeAttr(params.testId || params.test_id);
      var byTid = document.querySelector('[data-testid="' + tid + '"],[data-test-id="' + tid + '"]');
      if (byTid) return byTid;
      throw new Error("未找到 testId 元素：" + (params.testId || params.test_id));
    }
    var locText = opts.ignoreTextLocator ? (params.targetText || "") : (params.targetText || params.text || "");
    var locLabel = opts.ignoreLabelLocator ? "" : (params.label || "");
    var locPlaceholder = params.placeholder || "";
    if (params.role || locText || locLabel || locPlaceholder) {
      var all = document.querySelectorAll("a,button,input,textarea,select,[role],[tabindex],h1,h2,h3,h4,h5,h6,label,p,span,div");
      var wantRole = params.role ? String(params.role).toLowerCase() : "";
      var wantText = String(locText || locLabel || locPlaceholder).toLowerCase();
      var exact = params.exact === true;
      for (var i = 0; i < all.length; i++) {
        var el = all[i];
        if (shouldSkipSubtree(el) || !isRenderableNode(el)) continue;
        if (wantRole && inferRole(el) !== wantRole) continue;
        var hay = locPlaceholder
          ? String(el.getAttribute("placeholder") || "").toLowerCase()
          : accessibleName(el).toLowerCase();
        if (!wantText || (exact ? hay === wantText : hay.indexOf(wantText) >= 0)) return el;
      }
      throw new Error("未找到匹配的语义元素");
    }
    if (typeof params.x === "number" && typeof params.y === "number") {
      var atPt = elementAtPoint(params.x, params.y);
      if (atPt) return atPt;
    }
    return null;
  }

  function makePointerOrMouse(type, init) {
    if (type.indexOf("pointer") === 0 && typeof root.PointerEvent === "function") {
      return new root.PointerEvent(type, init);
    }
    return new MouseEvent(type, init);
  }

  function dispatchPointerClick(el, overrideX, overrideY, doubleClick) {
    try { el.scrollIntoView({ block: "nearest", inline: "nearest" }); } catch (_) {}
    var r = el.getBoundingClientRect();
    var x = typeof overrideX === "number" ? overrideX : Math.round(r.left + r.width / 2);
    var y = typeof overrideY === "number" ? overrideY : Math.round(r.top + r.height / 2);
    showAgentCursor(x, y, true);
    var opts = { bubbles: true, cancelable: true, composed: true, clientX: x, clientY: y, view: root, buttons: 1 };
    try { el.focus && el.focus(); } catch (_) {}
    ["pointerdown", "mousedown", "pointerup", "mouseup", "click"].forEach(function (evName) {
      el.dispatchEvent(makePointerOrMouse(evName, opts));
    });
    if (doubleClick) el.dispatchEvent(new MouseEvent("dblclick", opts));
    return { x: x, y: y };
  }

  var KEY_CODE_MAP = {
    Enter: { code: "Enter", keyCode: 13 },
    Escape: { code: "Escape", keyCode: 27 },
    Tab: { code: "Tab", keyCode: 9 },
    Backspace: { code: "Backspace", keyCode: 8 },
    Delete: { code: "Delete", keyCode: 46 },
    ArrowUp: { code: "ArrowUp", keyCode: 38 },
    ArrowDown: { code: "ArrowDown", keyCode: 40 },
    ArrowLeft: { code: "ArrowLeft", keyCode: 37 },
    ArrowRight: { code: "ArrowRight", keyCode: 39 },
    " ": { code: "Space", keyCode: 32 },
    Space: { code: "Space", keyCode: 32 },
  };

  function performBrowserAction(action, params) {
    params = params || {};
    if (action === "click" || action === "double_click" || action === "hover") {
      var el = resolveTargetElement(params);
      if (!el) throw new Error("未找到可操作目标");
      if (action === "hover") {
        try { el.scrollIntoView({ block: "nearest", inline: "nearest" }); } catch (_) {}
        var hr = el.getBoundingClientRect();
        var hx = typeof params.x === "number" ? params.x : Math.round(hr.left + hr.width / 2);
        var hy = typeof params.y === "number" ? params.y : Math.round(hr.top + hr.height / 2);
        showAgentCursor(hx, hy, false);
        el.dispatchEvent(makePointerOrMouse("pointermove", { bubbles: true, composed: true, clientX: hx, clientY: hy }));
        el.dispatchEvent(new MouseEvent("mouseover", { bubbles: true, composed: true, clientX: hx, clientY: hy }));
        el.dispatchEvent(new MouseEvent("mouseenter", { bubbles: false, composed: true, clientX: hx, clientY: hy }));
        return { ok: true, action: action, target: buildSelector(el), x: hx, y: hy };
      }
      var pt = dispatchPointerClick(el, params.x, params.y, action === "double_click");
      return { ok: true, action: action, target: buildSelector(el), x: pt.x, y: pt.y };
    }
    if (action === "type" || action === "set_value") {
      var input = resolveTargetElement(params, { ignoreTextLocator: true }) || document.activeElement;
      if (!input || input === document.body) throw new Error("未找到可输入元素");
      var inputType = String(input.getAttribute ? (input.getAttribute("type") || "") : (input.type || "")).toLowerCase();
      if (inputType === "password" && params.allowPassword !== true) {
        throw new Error("安全策略已阻止 Agent 自动填写密码输入框，请由用户手动输入");
      }
      try { input.scrollIntoView({ block: "nearest", inline: "nearest" }); } catch (_) {}
      var ir = input.getBoundingClientRect();
      showAgentCursor(Math.round(ir.left + ir.width / 2), Math.round(ir.top + ir.height / 2), true);
      input.focus();
      var txt = String(params.text != null ? params.text : (params.value != null ? params.value : ""));
      if (input.isContentEditable) {
        input.textContent = (action === "set_value" || params.clear === true) ? txt : ((input.textContent || "") + txt);
      } else {
        var nextVal = (action === "set_value" || params.clear === true) ? txt : (String(input.value || "") + txt);
        var usedSetter = false;
        try {
          var isTextArea = typeof root.HTMLTextAreaElement === "function" && input instanceof root.HTMLTextAreaElement;
          var isHtmlInput = typeof root.HTMLInputElement === "function" && input instanceof root.HTMLInputElement;
          var proto = isTextArea ? root.HTMLTextAreaElement.prototype : (isHtmlInput ? root.HTMLInputElement.prototype : null);
          var desc = proto && Object.getOwnPropertyDescriptor(proto, "value");
          if (desc && typeof desc.set === "function") { desc.set.call(input, nextVal); usedSetter = true; }
        } catch (_) {}
        if (!usedSetter) input.value = nextVal;
      }
      input.dispatchEvent(new Event("input", { bubbles: true, composed: true }));
      input.dispatchEvent(new Event("change", { bubbles: true, composed: true }));
      if (params.submit === true) {
        var kd = new KeyboardEvent("keydown", { key: "Enter", code: "Enter", keyCode: 13, which: 13, bubbles: true, cancelable: true, composed: true });
        input.dispatchEvent(kd);
        input.dispatchEvent(new KeyboardEvent("keyup", { key: "Enter", code: "Enter", keyCode: 13, which: 13, bubbles: true, composed: true }));
        if (!kd.defaultPrevented && input.form && typeof input.form.requestSubmit === "function") input.form.requestSubmit();
      }
      return { ok: true, action: action, target: buildSelector(input), length: txt.length };
    }
    if (action === "press_key") {
      var target = resolveTargetElement(params) || document.activeElement || document.body;
      var key = String(params.key || "Enter");
      var mapped = KEY_CODE_MAP[key];
      var code = mapped ? mapped.code : (/^[a-zA-Z]$/.test(key) ? "Key" + key.toUpperCase() : (/^[0-9]$/.test(key) ? "Digit" + key : key));
      var kc = mapped ? mapped.keyCode : (key.length === 1 ? key.toUpperCase().charCodeAt(0) : 0);
      var evInit = {
        key: key === "Space" ? " " : key, code: code, keyCode: kc, which: kc,
        ctrlKey: params.ctrl === true, shiftKey: params.shift === true, altKey: params.alt === true, metaKey: params.meta === true,
        bubbles: true, cancelable: true, composed: true,
      };
      var downEv = new KeyboardEvent("keydown", evInit);
      target.dispatchEvent(downEv);
      target.dispatchEvent(new KeyboardEvent("keypress", evInit));
      target.dispatchEvent(new KeyboardEvent("keyup", evInit));
      if (!downEv.defaultPrevented && key === "Enter") {
        if (target.form && typeof target.form.requestSubmit === "function") target.form.requestSubmit();
        else if (/^(BUTTON|A)$/i.test(target.tagName)) target.click();
      }
      return { ok: true, key: key, code: code };
    }
    if (action === "select_option") {
      var hasExplicitLoc = params.elementIndex != null || params.element_index != null || params.selector || params.testId || params.test_id || params.role || params.placeholder || (typeof params.x === "number" && typeof params.y === "number");
      var sel = resolveTargetElement(params, { ignoreLabelLocator: hasExplicitLoc && !params.optionLabel });
      if (!sel || sel.tagName !== "SELECT") throw new Error("目标不是 <select> 下拉框");
      var wantVal = params.value != null ? String(params.value) : null;
      var wantLabel = params.optionLabel != null ? String(params.optionLabel) : (hasExplicitLoc && params.label != null ? String(params.label) : null);
      var matched = false;
      for (var oi = 0; oi < sel.options.length; oi++) {
        var opt = sel.options[oi];
        var optLabel = String(opt.text != null ? opt.text : (opt.textContent || "")).trim();
        if ((wantVal != null && opt.value === wantVal) || (wantLabel != null && optLabel === wantLabel.trim())) {
          sel.selectedIndex = oi; matched = true; break;
        }
      }
      if (!matched) throw new Error("下拉框中未找到指定选项");
      sel.dispatchEvent(new Event("input", { bubbles: true, composed: true }));
      sel.dispatchEvent(new Event("change", { bubbles: true, composed: true }));
      return { ok: true, value: sel.value };
    }
    if (action === "scroll") {
      var hasTarget = params.elementIndex != null || params.element_index != null || params.selector || params.testId || params.role || params.label;
      var elScroll = hasTarget ? resolveTargetElement(params) : null;
      var hasExplicitDelta = typeof params.dx === "number" || typeof params.dy === "number";
      var dir = params.direction ? String(params.direction).toLowerCase() : (hasExplicitDelta ? "" : "down");
      var pages = Number(params.pages) || 0.8;
      var dx = typeof params.dx === "number" ? params.dx : (dir === "left" ? -320 * pages : dir === "right" ? 320 * pages : 0);
      var dy = typeof params.dy === "number" ? params.dy : (dir === "up" ? -(root.innerHeight || 600) * pages : dir === "down" ? (root.innerHeight || 600) * pages : 0);
      if (elScroll && elScroll !== document.body && elScroll !== document.documentElement) {
        elScroll.scrollBy({ left: dx, top: dy, behavior: "instant" });
        renderMarkers();
        return { ok: true, scrollX: Math.round(elScroll.scrollLeft || 0), scrollY: Math.round(elScroll.scrollTop || 0) };
      }
      root.scrollBy({ left: dx, top: dy, behavior: "instant" });
      renderMarkers();
      return { ok: true, scrollX: Math.round(root.scrollX || 0), scrollY: Math.round(root.scrollY || 0) };
    }
    if (action === "drag") {
      var fx = Number(params.fromX || (params.from && params.from.x) || 0);
      var fy = Number(params.fromY || (params.from && params.from.y) || 0);
      var tx = Number(params.toX || (params.to && params.to.x) || 0);
      var ty = Number(params.toY || (params.to && params.to.y) || 0);
      var mx = Math.round((fx + tx) / 2);
      var my = Math.round((fy + ty) / 2);
      var startEl = elementAtPoint(fx, fy) || document.body;
      var endEl = elementAtPoint(tx, ty) || document.body;
      showAgentCursor(fx, fy, true);
      startEl.dispatchEvent(makePointerOrMouse("pointerdown", { bubbles: true, cancelable: true, composed: true, clientX: fx, clientY: fy, buttons: 1 }));
      startEl.dispatchEvent(new MouseEvent("mousedown", { bubbles: true, cancelable: true, composed: true, clientX: fx, clientY: fy, buttons: 1 }));
      showAgentCursor(mx, my, false);
      startEl.dispatchEvent(makePointerOrMouse("pointermove", { bubbles: true, composed: true, clientX: mx, clientY: my, buttons: 1 }));
      startEl.dispatchEvent(new MouseEvent("mousemove", { bubbles: true, composed: true, clientX: mx, clientY: my, buttons: 1 }));
      showAgentCursor(tx, ty, false);
      endEl.dispatchEvent(makePointerOrMouse("pointermove", { bubbles: true, composed: true, clientX: tx, clientY: ty, buttons: 1 }));
      endEl.dispatchEvent(new MouseEvent("mousemove", { bubbles: true, composed: true, clientX: tx, clientY: ty, buttons: 1 }));
      endEl.dispatchEvent(makePointerOrMouse("pointerup", { bubbles: true, cancelable: true, composed: true, clientX: tx, clientY: ty, buttons: 0 }));
      endEl.dispatchEvent(new MouseEvent("mouseup", { bubbles: true, cancelable: true, composed: true, clientX: tx, clientY: ty, buttons: 0 }));
      return { ok: true, from: { x: fx, y: fy }, to: { x: tx, y: ty } };
    }
    throw new Error("不支持的浏览器动作：" + action);
  }

  function extractReadableContent(maxChars) {
    var limit = Math.min(80000, Math.max(1000, Number(maxChars) || 24000));
    var main = document.querySelector("main, [role='main']") || document.querySelector("article") || document.body;
    if (main && shouldSkipSubtree(main)) main = document.body;
    var text = main ? String(main.innerText || main.textContent || "") : "";
    text = text.replace(/\n{3,}/g, "\n\n").trim();
    var links = [];
    var anchors = document.querySelectorAll("a[href]");
    for (var i = 0; i < anchors.length && links.length < 40; i++) {
      var a = anchors[i];
      if (shouldSkipSubtree(a) || !isRenderableNode(a)) continue;
      var label = (a.innerText || a.textContent || "").replace(/\s+/g, " ").trim().slice(0, 80);
      if (label) links.push({ text: label, href: a.href });
    }
    return { ok: true, url: String(location.href || ""), title: String(document.title || ""), truncated: text.length > limit, text: text.slice(0, limit), links: links };
  }

  function buildDomSnapshot(maxChars) {
    var limit = Math.min(100000, Math.max(2000, Number(maxChars) || 40000));
    var html = document.documentElement ? String(document.documentElement.outerHTML || "") : "";
    html = html
      .replace(/<div[^>]*id="galiais-browser-overlay-root"[^>]*>[\s\S]*?<\/div>/gi, "")
      .replace(/<style[^>]*id="galiais-browser-design-draft-style"[^>]*>[\s\S]*?<\/style>/gi, "");
    return { ok: true, url: String(location.href || ""), title: String(document.title || ""), truncated: html.length > limit, html: html.slice(0, limit) };
  }

  // ---- WebMCP Protocol Bridge ----
  function notifyWebMcpInventory() {
    var list = [];
    var totalBytes = 0;
    state.webMcpTools.forEach(function (t) {
      if (list.length >= MAX_WEBMCP_TOOLS) return;
      var desc = {
        name: t.name,
        description: String(t.description || "").slice(0, 500),
        inputSchema: t.inputSchema || { type: "object", properties: {} },
        source: t.source || "imperative",
      };
      var size = safeJsonStringify(desc).length;
      if (totalBytes + size > MAX_WEBMCP_BYTES) return;
      totalBytes += size;
      list.push(desc);
    });
    emitHost("webmcp_inventory", { url: String(location.href || ""), tools: list });
    return list;
  }

  function scanDeclarativeWebMcpForms() {
    state.webMcpTools.forEach(function (t, k) {
      if (t.source === "declarative_form") state.webMcpTools.delete(k);
    });
    var forms = document.querySelectorAll("form[toolname]");
    for (var i = 0; i < forms.length; i++) {
      var form = forms[i];
      var name = (form.getAttribute("toolname") || "").trim();
      if (!name) continue;
      var props = {};
      var required = [];
      var inputs = form.querySelectorAll("input[name],textarea[name],select[name]");
      for (var j = 0; j < inputs.length; j++) {
        var inp = inputs[j];
        var fname = inp.getAttribute("name");
        if (!fname) continue;
        props[fname] = { type: "string", description: inp.getAttribute("toolparamdescription") || inp.getAttribute("placeholder") || fname };
        if (inp.required) required.push(fname);
      }
      state.webMcpTools.set(name, {
        name: name,
        description: form.getAttribute("tooldescription") || ("Submit form " + name),
        inputSchema: { type: "object", properties: props, required: required },
        source: "declarative_form",
        formElement: form,
        execute: null,
      });
    }
  }

  function installWebMcpBridge() {
    try {
      if (!root.navigator) return;
      if (!root.navigator.modelContext) {
        var modelContext = {
          provideContext: function (opts) {
            state.webMcpTools.clear();
            var tools = (opts && Array.isArray(opts.tools)) ? opts.tools : [];
            for (var i = 0; i < tools.length && state.webMcpTools.size < MAX_WEBMCP_TOOLS; i++) {
              var t = tools[i];
              if (t && typeof t.name === "string" && t.name.trim()) {
                state.webMcpTools.set(t.name.trim(), {
                  name: t.name.trim(), description: t.description || "",
                  inputSchema: t.inputSchema || { type: "object", properties: {} },
                  source: "imperative", execute: typeof t.execute === "function" ? t.execute : null,
                });
              }
            }
            scanDeclarativeWebMcpForms();
            notifyWebMcpInventory();
          },
          registerTool: function (t) {
            if (!t || typeof t.name !== "string" || !t.name.trim()) return;
            if (state.webMcpTools.size >= MAX_WEBMCP_TOOLS) return;
            state.webMcpTools.set(t.name.trim(), {
              name: t.name.trim(), description: t.description || "",
              inputSchema: t.inputSchema || { type: "object", properties: {} },
              source: "imperative", execute: typeof t.execute === "function" ? t.execute : null,
            });
            notifyWebMcpInventory();
          },
          unregisterTool: function (name) {
            if (state.webMcpTools.delete(String(name || ""))) notifyWebMcpInventory();
          },
          clearContext: function () {
            state.webMcpTools.clear();
            scanDeclarativeWebMcpForms();
            notifyWebMcpInventory();
          },
        };
        Object.defineProperty(root.navigator, "modelContext", { value: modelContext, configurable: true, enumerable: true });
      }
      scanDeclarativeWebMcpForms();
    } catch (_) {}
  }

  async function invokeWebMcpTool(name, input) {
    scanDeclarativeWebMcpForms();
    var tool = state.webMcpTools.get(String(name || ""));
    if (!tool) throw new Error("未找到 WebMCP 工具：" + name);
    if (typeof tool.execute === "function") {
      var res = await tool.execute(input || {}, {
        requestUserInteraction: async function (fn) { return typeof fn === "function" ? await fn() : null; },
      });
      return { ok: true, name: tool.name, result: res == null ? null : res };
    }
    if (tool.formElement && tool.formElement.isConnected) {
      var args = input || {};
      var keys = Object.keys(args);
      for (var i = 0; i < keys.length; i++) {
        var field = tool.formElement.querySelector('[name="' + cssEscapeAttr(keys[i]) + '"]');
        if (field) {
          field.value = String(args[keys[i]]);
          field.dispatchEvent(new Event("input", { bubbles: true }));
          field.dispatchEvent(new Event("change", { bubbles: true }));
        }
      }
      if (typeof tool.formElement.requestSubmit === "function") tool.formElement.requestSubmit();
      else tool.formElement.submit();
      return { ok: true, name: tool.name, submittedForm: true };
    }
    throw new Error("WebMCP 工具缺少可执行处理器：" + name);
  }

  // ---- Console, Network (with tuple-array redaction!) & SPA Navigation Hooks ----
  function sanitizeHeaders(raw) {
    var out = {};
    if (!raw) return out;
    try {
      if (Array.isArray(raw)) {
        for (var i = 0; i < raw.length; i++) {
          var pair = raw[i];
          if (Array.isArray(pair) && pair.length >= 2) {
            var k = String(pair[0]);
            out[k] = SECRET_HEADER_RE.test(k) ? "[REDACTED]" : safeTruncate(pair[1], 200);
          }
        }
      } else if (typeof raw.forEach === "function") {
        raw.forEach(function (v, k) {
          var key = String(k);
          out[key] = SECRET_HEADER_RE.test(key) ? "[REDACTED]" : safeTruncate(v, 200);
        });
      } else if (typeof raw === "object") {
        Object.keys(raw).forEach(function (k) {
          out[k] = SECRET_HEADER_RE.test(k) ? "[REDACTED]" : safeTruncate(raw[k], 200);
        });
      }
    } catch (_) {}
    return out;
  }

  function installTelemetryHooks() {
    if (root.__galiaisTelemetryHooked) return;
    root.__galiaisTelemetryHooked = true;
    ["log", "info", "warn", "error", "debug"].forEach(function (level) {
      var orig = console[level];
      if (typeof orig !== "function") return;
      console[level] = function () {
        try {
          var parts = [];
          for (var i = 0; i < arguments.length; i++) {
            var a = arguments[i];
            if (typeof a === "string") parts.push(a);
            else if (a instanceof Error) parts.push(a.stack || (a.name + ": " + a.message));
            else {
              try { parts.push(safeJsonStringify(a)); } catch (_) { parts.push(redactString(a)); }
            }
          }
          emitHost("console", { level: level, message: safeTruncate(parts.join(" "), MAX_CONSOLE_TEXT), ts: Date.now() });
        } catch (_) {}
        return orig.apply(console, arguments);
      };
    });

    root.addEventListener("error", function (ev) {
      emitHost("console", {
        level: "error",
        message: safeTruncate((ev.message || "Error") + (ev.filename ? " @ " + ev.filename + ":" + ev.lineno : ""), MAX_CONSOLE_TEXT),
        ts: Date.now(),
      });
    });

    root.addEventListener("unhandledrejection", function (ev) {
      var reason = ev && ev.reason ? (ev.reason.stack || ev.reason.message || redactString(ev.reason)) : "Unhandled Promise Rejection";
      emitHost("console", { level: "error", message: safeTruncate("UnhandledRejection: " + reason, MAX_CONSOLE_TEXT), ts: Date.now() });
    });

    if (typeof root.fetch === "function") {
      var origFetch = root.fetch;
      root.fetch = function (input, init) {
        var started = Date.now();
        var method = (init && init.method) || (input && input.method) || "GET";
        var url = typeof input === "string" ? input : ((input && (input.url || input.href)) || "");
        var reqHeaders = sanitizeHeaders((init && init.headers) || (input && input.headers));
        return origFetch.apply(this, arguments).then(function (resp) {
          emitHost("network", {
            kind: "fetch", method: String(method).toUpperCase(), url: safeTruncate(url, 600),
            status: resp.status, ok: resp.ok, durationMs: Date.now() - started, requestHeaders: reqHeaders, ts: started,
          });
          return resp;
        }, function (err) {
          emitHost("network", {
            kind: "fetch", method: String(method).toUpperCase(), url: safeTruncate(url, 600),
            status: 0, ok: false, error: safeTruncate(err && err.message ? err.message : err, 300),
            durationMs: Date.now() - started, requestHeaders: reqHeaders, ts: started,
          });
          throw err;
        });
      };
    }

    if (root.XMLHttpRequest && root.XMLHttpRequest.prototype) {
      var origOpen = root.XMLHttpRequest.prototype.open;
      var origSetHeader = root.XMLHttpRequest.prototype.setRequestHeader;
      var origSend = root.XMLHttpRequest.prototype.send;
      root.XMLHttpRequest.prototype.open = function (method, url) {
        this.__galiaisNet = { method: String(method || "GET").toUpperCase(), url: String(url || ""), headers: {}, started: 0 };
        return origOpen.apply(this, arguments);
      };
      if (typeof origSetHeader === "function") {
        root.XMLHttpRequest.prototype.setRequestHeader = function (k, v) {
          if (this.__galiaisNet) this.__galiaisNet.headers[String(k)] = String(v);
          return origSetHeader.apply(this, arguments);
        };
      }
      root.XMLHttpRequest.prototype.send = function () {
        var meta = this.__galiaisNet || { method: "GET", url: "", headers: {} };
        meta.started = Date.now();
        this.addEventListener("loadend", function () {
          emitHost("network", {
            kind: "xhr", method: meta.method, url: safeTruncate(meta.url, 600),
            status: this.status || 0, ok: this.status >= 200 && this.status < 400,
            durationMs: Date.now() - meta.started, requestHeaders: sanitizeHeaders(meta.headers), ts: meta.started,
          });
        }, { once: true });
        return origSend.apply(this, arguments);
      };
    }

    // SPA route change notifications
    function notifyUrlChanged() {
      emitHost("url_changed", { url: String(location.href || ""), title: String(document.title || "") });
      scanDeclarativeWebMcpForms();
      notifyWebMcpInventory();
    }
    if (root.history && typeof root.history.pushState === "function") {
      var origPush = root.history.pushState;
      var origReplace = root.history.replaceState;
      root.history.pushState = function () { var r = origPush.apply(this, arguments); notifyUrlChanged(); return r; };
      root.history.replaceState = function () { var r = origReplace.apply(this, arguments); notifyUrlChanged(); return r; };
    }
    root.addEventListener("popstate", notifyUrlChanged);
    root.addEventListener("hashchange", notifyUrlChanged);
  }

  var rafScheduled = false;
  function scheduleMarkerReposition() {
    if (rafScheduled) return;
    rafScheduled = true;
    var run = function () {
      rafScheduled = false;
      renderMarkers();
      if (state.hoveredEl) showHover(state.hoveredEl);
    };
    if (typeof root.requestAnimationFrame === "function") root.requestAnimationFrame(run);
    else setTimeout(run, 16);
  }

  // ---- Fail-Closed Command Dispatcher ----
  function dispatchCommand(nonce, cmd, params) {
    if (!BRIDGE_NONCE || nonce !== BRIDGE_NONCE) return { ok: false, error: "invalid runtime nonce" };
    params = params || {};
    switch (cmd) {
      case "set_mode": return setInteractionMode(params.mode);
      case "set_agent_controlling":
        state.agentControlling = params.active === true;
        if (!state.agentControlling && cursorEl) cursorEl.style.display = "none";
        setInteractionMode(state.mode);
        return { ok: true, agentControlling: state.agentControlling };
      case "sync_markers":
        state.markers = Array.isArray(params.markers) ? params.markers : [];
        if (typeof params.showMarkers === "boolean") state.showMarkers = params.showMarkers;
        renderMarkers();
        return { ok: true, count: state.markers.length };
      case "set_show_markers":
        state.showMarkers = params.show !== false;
        renderMarkers();
        return { ok: true, showMarkers: state.showMarkers };
      case "set_original_view":
        state.originalView = params.enabled === true;
        refreshDesignStyleSheet();
        renderMarkers();
        return { ok: true, originalView: state.originalView };
      case "apply_design_draft": return applyDesignDraft(params.draft);
      case "remove_design_draft": return removeDesignDraft(params.id);
      case "clear_design_drafts": return clearAllDesignDrafts();
      case "capture_text_selection": return captureTextSelection();
      case "inspect_element": {
        var target = resolveTargetElement(params);
        if (!target) return { ok: false, error: "未找到目标元素" };
        return { ok: true, element: describeElement(target, params.x, params.y) };
      }
      case "ax_snapshot": return buildAxSnapshot(params);
      case "dom_snapshot": return buildDomSnapshot(params.maxChars);
      case "text_content": return extractReadableContent(params.maxChars);
      case "act": return performBrowserAction(params.action, params);
      case "webmcp_list": scanDeclarativeWebMcpForms(); return { ok: true, tools: notifyWebMcpInventory() };
      case "webmcp_call": return invokeWebMcpTool(params.name, params.arguments || params.input || {});
      case "show_cursor": showAgentCursor(Number(params.x) || 0, Number(params.y) || 0, params.pulse === true); return { ok: true };
      default: return { ok: false, error: "unknown browser runtime command: " + cmd };
    }
  }

  Object.defineProperty(root, "__galiaisBrowserExec", {
    value: function (nonce, cmd, paramsJson) {
      try {
        var params = typeof paramsJson === "string" ? JSON.parse(paramsJson) : (paramsJson || {});
        var result = dispatchCommand(nonce, cmd, params);
        if (result && typeof result.then === "function") {
          var reqId = params && params._asyncId ? String(params._asyncId) : "";
          result.then(function (val) {
            if (reqId) emitHost("async_result", { id: reqId, ok: true, data: val });
          }, function (err) {
            if (reqId) emitHost("async_result", { id: reqId, ok: false, error: err && err.message ? err.message : redactString(err) });
          });
          return safeJsonStringify({ ok: true, pending: true, asyncId: reqId });
        }
        return safeJsonStringify(result);
      } catch (err) {
        return safeJsonStringify({ ok: false, error: err && err.message ? err.message : redactString(err) });
      }
    },
    configurable: false,
    enumerable: false,
    writable: false,
  });

  // Auto-boot inside isolated IIFE using local INJECTED_NONCE (zero hijackable global init!)
  ensureOverlay();
  bindOverlayInteractions();
  installWebMcpBridge();
  installTelemetryHooks();
  root.addEventListener("scroll", scheduleMarkerReposition, { passive: true, capture: true });
  root.addEventListener("resize", scheduleMarkerReposition, { passive: true });
  if (typeof root.MutationObserver === "function" && document.documentElement) {
    try {
      var mo = new root.MutationObserver(function () {
        if (state.markers.length > 0) scheduleMarkerReposition();
      });
      mo.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ["style", "class"] });
    } catch (_) {}
  }
  emitHost("runtime_ready", {
    url: String(location.href || ""),
    title: String(document.title || ""),
    viewport: { width: root.innerWidth || 0, height: root.innerHeight || 0 },
  });
  notifyWebMcpInventory();
})(typeof window !== "undefined" ? window : globalThis);
