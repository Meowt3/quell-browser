"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const TRANSLATE_JS = fs.readFileSync(
  path.join(__dirname, "../assets/extensions/quell_shield/translate.js"),
  "utf8"
);

// Minimal deterministic DOM implementation for testing translate.js whole-block
// serialization, live element preservation, zero-XSS tokenization, and 1-tap restore.
class FakeNode {
  constructor(nodeType) {
    this.nodeType = nodeType;
    this.parentNode = null;
    this.childNodes = [];
  }
  get firstChild() { return this.childNodes[0] || null; }
  get nextSibling() {
    if (!this.parentNode) return null;
    const i = this.parentNode.childNodes.indexOf(this);
    return i >= 0 && i + 1 < this.parentNode.childNodes.length ? this.parentNode.childNodes[i + 1] : null;
  }
  get isConnected() {
    let cur = this;
    while (cur) {
      if (cur._isDocRoot) return true;
      cur = cur.parentNode;
    }
    return false;
  }
  appendChild(child) {
    if (child.nodeType === 11) {
      const moved = child.childNodes.slice();
      for (const n of moved) this.appendChild(n);
      return child;
    }
    if (child.parentNode) child.parentNode.removeChild(child);
    child.parentNode = this;
    this.childNodes.push(child);
    return child;
  }
  removeChild(child) {
    const i = this.childNodes.indexOf(child);
    if (i >= 0) {
      this.childNodes.splice(i, 1);
      child.parentNode = null;
    }
    return child;
  }
}

class FakeText extends FakeNode {
  constructor(val) {
    super(3);
    this.nodeValue = String(val);
  }
  get textContent() { return this.nodeValue; }
}

class FakeFragment extends FakeNode {
  constructor() { super(11); }
}

class FakeElement extends FakeNode {
  constructor(tagName, attrs = {}) {
    super(1);
    this.tagName = tagName.toUpperCase();
    this.attrs = { ...attrs };
    this.hidden = false;
    this.isContentEditable = attrs.contenteditable === "true";
    const cls = (attrs.class || "").split(/\s+/).filter(Boolean);
    this.classList = { contains: (c) => cls.includes(c) };
  }
  get parentElement() { return this.parentNode && this.parentNode.nodeType === 1 ? this.parentNode : null; }
  get firstElementChild() { return this.childNodes.find((c) => c.nodeType === 1) || null; }
  get nextElementSibling() {
    if (!this.parentNode) return null;
    const sibs = this.parentNode.childNodes;
    const i = sibs.indexOf(this);
    for (let j = i + 1; j < sibs.length; j++) if (sibs[j].nodeType === 1) return sibs[j];
    return null;
  }
  getAttribute(k) { return Object.prototype.hasOwnProperty.call(this.attrs, k) ? this.attrs[k] : null; }
  get textContent() { return this.childNodes.map((c) => c.textContent).join(""); }
  getBoundingClientRect() { return { top: 100, bottom: 200, left: 0, right: 300, width: 300, height: 100 }; }
}

function el(tag, attrs, ...children) {
  const node = new FakeElement(tag, attrs);
  for (const ch of children) {
    node.appendChild(typeof ch === "string" ? new FakeText(ch) : ch);
  }
  return node;
}

function runTranslatorHarness(body, title, responder) {
  class HTMLDocument {}
  const doc = Object.assign(new HTMLDocument(), {
    title,
    body,
    _isDocRoot: true,
    createTextNode: (s) => new FakeText(s),
    createDocumentFragment: () => new FakeFragment(),
    createTreeWalker: () => ({ nextNode: () => null })
  });
  body.parentNode = doc;

  let msgListener = null;
  const sentBatches = [];
  const sandbox = {
    HTMLDocument,
    NodeFilter: { SHOW_TEXT: 4 },
    location: { protocol: "https:" },
    document: doc,
    innerHeight: 900,
    innerWidth: 420,
    getComputedStyle: () => ({ display: "block", visibility: "visible" }),
    addEventListener: () => {},
    removeEventListener: () => {},
    setTimeout,
    clearTimeout,
    MutationObserver: class { observe() {} disconnect() {} },
    browser: {
      runtime: {
        onMessage: { addListener: (fn) => { msgListener = fn; } },
        sendMessage: async (msg) => {
          sentBatches.push(msg);
          return responder(msg);
        }
      }
    }
  };
  sandbox.window = sandbox;
  sandbox.top = sandbox;
  vm.runInNewContext(TRANSLATE_JS, sandbox);
  assert.ok(msgListener, "translate.js must register runtime.onMessage listener");
  return { doc, msgListener, sentBatches };
}

test("whole-block HTML translation preserves live links, opaque code, XSS safety, and exact 1-tap restore", async () => {
  const linkIronOxides = el("a", { href: "/wiki/Iron_oxide" }, "iron oxides");
  const linkIron = el("a", { href: "/wiki/Iron" }, "iron");
  const codeNode = el("code", {}, "cargo test");
  const skippedSpan = el("span", { translate: "no" }, "DO_NOT_TOUCH");

  const p1 = el(
    "p",
    {},
    el("b", {}, "Rust"),
    " is a mixture of ",
    linkIronOxides,
    " formed by ",
    linkIron,
    " and ",
    codeNode,
    " (",
    skippedSpan,
    ") when x < 10."
  );
  const body = el("body", {}, p1);

  const { doc, msgListener, sentBatches } = runTranslatorHarness(body, "Rust - Wikipedia", (msg) => {
    assert.equal(msg.type, "translate_batch");
    const trs = msg.segments.map((s) => {
      if (s.id === 0) return { id: 0, text: "Ржавчина — Википедия" };
      // Verify serializer kept inline links & opaque code/translate=no placeholders
      assert.ok(s.text.includes('<i id="1">iron oxides</i>'), s.text);
      assert.ok(s.text.includes('<x id="3"></x>'), s.text);
      assert.ok(s.text.includes('<x id="4"></x>'), s.text);
      assert.ok(s.text.includes("x &lt; 10"), s.text);
      // Inject an XSS payload + raw `<` to prove zero-XSS tokenizer neutralizes it
      return {
        id: s.id,
        text: '<i id="0">Ржавчина</i> — смесь <i id="1">оксидов железа</i> из <i id="2">железа</i> и <x id="3"></x> (<x id="4"></x>) при x < 10 <script>alert(1)</script>.'
      };
    });
    return { translations: trs };
  });

  const res = await msgListener({ type: "quell_translate_start", targetLang: "ru" });
  assert.equal(res.ok, true);
  assert.equal(doc.title, "Ржавчина — Википедия");

  // Exact live DOM link references must be preserved (never cloned or destroyed!)
  assert.equal(linkIronOxides.parentNode, p1);
  assert.equal(linkIronOxides.textContent, "оксидов железа");
  assert.equal(linkIron.parentNode, p1);
  assert.equal(linkIron.textContent, "железа");
  assert.equal(codeNode.parentNode, p1);
  assert.equal(codeNode.textContent, "cargo test");
  assert.equal(skippedSpan.parentNode, p1);
  assert.equal(skippedSpan.textContent, "DO_NOT_TOUCH");

  // No injected <script> element was created in DOM
  assert.equal(p1.childNodes.some((n) => n.nodeType === 1 && n.tagName === "SCRIPT"), false);
  assert.ok(p1.textContent.includes("при x < 10"), p1.textContent);

  // Instant 1-tap restore returns exact original text and DOM structure
  const restored = await msgListener({ type: "quell_translate_restore" });
  assert.equal(restored.restored, true);
  assert.equal(doc.title, "Rust - Wikipedia");
  assert.equal(linkIronOxides.textContent, "iron oxides");
  assert.equal(linkIron.textContent, "iron");
  assert.equal(codeNode.textContent, "cargo test");
  assert.ok(p1.textContent.includes("Rust is a mixture of iron oxides formed by iron and cargo test (DO_NOT_TOUCH) when x < 10."), p1.textContent);

  // Re-translating after restore must NOT skip previously translated blocks!
  const beforeCalls = sentBatches.length;
  const res2 = await msgListener({ type: "quell_translate_start", targetLang: "ru" });
  assert.equal(res2.ok, true);
  assert.ok(sentBatches.length > beforeCalls);
  assert.equal(linkIronOxides.textContent, "оксидов железа");
});
