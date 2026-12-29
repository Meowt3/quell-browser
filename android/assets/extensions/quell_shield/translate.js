"use strict";

// Quell Rust Inline Page Translator v2 (whole-block inline-HTML translation).
// - Zero idle overhead: touches ZERO DOM until activated.
// - Translates complete sentences/blocks (<p>, <li>, <h1-h6>, <td>, leaf <div>, etc.)
//   with indexed inline placeholders (<i id="N">...</i> for <a>/<b>/<span> and
//   <x id="N"></x> for opaque <code>/<img>/<svg>) so grammar, cases, word order,
//   and all live DOM links/event listeners stay 100% intact.
// - Dedicated zero-XSS tokenizer mounts ONLY original DOM elements + decoded text.
// - Full DOM snapshot per block enables instant <1ms restore to exact original state.
(() => {
  if (window !== window.top || !(document instanceof HTMLDocument)) return;
  const proto = (location.protocol || "").toLowerCase();
  if (proto !== "https:" && proto !== "http:") return;

  const SKIP_TAGS = new Set([
    "SCRIPT", "STYLE", "NOSCRIPT", "TEMPLATE", "CODE", "PRE", "KBD", "SAMP", "VAR",
    "TEXTAREA", "INPUT", "SELECT", "OPTION", "SVG", "MATH", "CANVAS", "IFRAME",
    "AUDIO", "VIDEO", "OBJECT", "EMBED", "HEAD", "META", "LINK"
  ]);

  // Inline phrasing tags that stay INSIDE a translated sentence block as <i id="N">...</i>
  const INLINE_TAGS = new Set([
    "A", "ABBR", "B", "BDI", "BDO", "BIG", "CITE", "DATA", "DEL", "DFN", "EM",
    "FONT", "I", "INS", "MARK", "Q", "S", "SMALL", "SPAN", "STRONG", "SUB",
    "SUP", "TIME", "TT", "U"
  ]);

  // Opaque inline atoms preserved untouched in sentence order via <x id="N"></x>
  const OPAQUE_INLINE_TAGS = new Set([
    "CODE", "KBD", "SAMP", "VAR", "BR", "WBR", "IMG", "PICTURE", "SVG", "MATH",
    "INPUT", "SELECT", "TEXTAREA", "METER", "PROGRESS", "AUDIO", "VIDEO", "CANVAS"
  ]);

  // Preferred semantic block containers
  const BLOCK_TAGS = new Set([
    "P", "H1", "H2", "H3", "H4", "H5", "H6", "LI", "TD", "TH", "BLOCKQUOTE",
    "FIGCAPTION", "DT", "DD", "SUMMARY", "CAPTION", "LEGEND", "LABEL", "BUTTON",
    "OPTION"
  ]);

  const MAX_BLOCK_MARKUP_CHARS = 2400;

  const RTL_LANGS = new Set(["ar", "he", "fa", "ur", "ps", "sd", "ug", "yi"]);

  let activeSession = 0;
  let activeLang = null;
  let originalTitle = null;
  let originalDir = null;
  let nextEntryId = 1;
  let scrollObserver = null;
  let scrollTimer = null;
  let isMutating = false;

  // Map<id, entry> for in-flight batches
  const entryById = new Map();
  // List of mutated entries (in application order) for exact 1-tap restore
  const appliedEntries = [];
  // Track already-queued elements/textNodes per translation session
  let queuedNodes = new WeakSet();

  function hasTranslatableLetter(str) {
    if (!str) return false;
    return /\p{L}/u.test(str);
  }

  function isElementSkipped(el) {
    if (!el || el.nodeType !== 1) return true;
    if (SKIP_TAGS.has(el.tagName)) return true;
    const tr = el.getAttribute("translate");
    if (tr && tr.toLowerCase() === "no") return true;
    if (el.classList && el.classList.contains("notranslate")) return true;
    if (el.isContentEditable) return true;
    return false;
  }

  function isHiddenElement(el) {
    if (el.hidden) return true;
    try {
      const cs = getComputedStyle(el);
      if (cs.display === "none" || cs.visibility === "hidden") return true;
    } catch (_) {}
    return false;
  }

  function escapeXmlText(str) {
    return str
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;");
  }

  function decodeHtmlEntities(str) {
    if (!str || str.indexOf("&") === -1) return str;
    return str.replace(/&(#x[0-9a-fA-F]+|#\d+|amp|lt|gt|quot|apos|nbsp);/g, (m, code) => {
      switch (code) {
        case "amp": return "&";
        case "lt": return "<";
        case "gt": return ">";
        case "quot": return "\"";
        case "apos": return "'";
        case "nbsp": return "\u00A0";
        default:
          if (code[0] === "#") {
            const num = code[1] === "x" || code[1] === "X"
              ? parseInt(code.slice(2), 16)
              : parseInt(code.slice(1), 10);
            if (Number.isFinite(num) && num > 0 && num <= 0x10FFFF) {
              try { return String.fromCodePoint(num); } catch (_) {}
            }
          }
          return m;
      }
    });
  }

  // Returns true if `el` contains any non-inline, non-opaque structural block descendant
  function hasStructuralBlockChild(el) {
    for (let child = el.firstElementChild; child; child = child.nextElementSibling) {
      const tag = child.tagName;
      if (INLINE_TAGS.has(tag) || OPAQUE_INLINE_TAGS.has(tag)) {
        // An inline wrapper (like <a><div>...</div></a>) could still wrap a block
        if (INLINE_TAGS.has(tag) && hasStructuralBlockChild(child)) return true;
        continue;
      }
      return true;
    }
    return false;
  }

  function isInlineOpaque(el) {
    if (OPAQUE_INLINE_TAGS.has(el.tagName)) return true;
    const tr = el.getAttribute("translate");
    if (tr && tr.toLowerCase() === "no") return true;
    if (el.classList && el.classList.contains("notranslate")) return true;
    if (el.isContentEditable) return true;
    if (!INLINE_TAGS.has(el.tagName)) return true;
    // Icon spans / empty badges with zero alphabetic letters stay opaque
    if (!hasTranslatableLetter(el.textContent || "")) return true;
    return false;
  }

  // Serializes a leaf block's childNodes into indexed `<i id="N">...</i>` + `<x id="N"></x>` markup
  // while capturing exact live DOM references & restore snapshots.
  function serializeBlock(blockEl) {
    const slots = [];
    const inlineSnapshots = [];

    function walkChildren(parent) {
      let markup = "";
      for (let node = parent.firstChild; node; node = node.nextSibling) {
        if (node.nodeType === 3) {
          markup += escapeXmlText(node.nodeValue || "");
        } else if (node.nodeType === 1) {
          if (isInlineOpaque(node)) {
            const slotIdx = slots.length;
            slots.push({ type: "opaque", node });
            markup += `<x id="${slotIdx}"></x>`;
          } else {
            const slotIdx = slots.length;
            slots.push({ type: "inline", node });
            inlineSnapshots.push({
              el: node,
              origChildren: Array.from(node.childNodes)
            });
            const inner = walkChildren(node);
            markup += `<i id="${slotIdx}">${inner}</i>`;
          }
        }
        // Comments / processing instructions ignored cleanly
      }
      return markup;
    }

    const origChildren = Array.from(blockEl.childNodes);
    const markup = walkChildren(blockEl);
    return {
      kind: "block",
      el: blockEl,
      origChildren,
      inlineSnapshots,
      slots,
      markup
    };
  }

  function inViewportRange(el, vh, vw) {
    const r = el.getBoundingClientRect();
    if (r.width === 0 && r.height === 0) return false;
    return !(r.bottom < -vh * 0.4 || r.top > vh * 1.9 || r.right < 0 || r.left > vw * 1.5);
  }

  function collectBatch(viewportOnly) {
    if (!document.body) return [];
    const vh = window.innerHeight || 900;
    const vw = window.innerWidth || 420;
    const out = [];
    const maxItems = viewportOnly ? 48 : 80;

    function addBlockEntry(el) {
      if (out.length >= maxItems || queuedNodes.has(el)) return;
      if (viewportOnly && !inViewportRange(el, vh, vw)) return;
      if (isHiddenElement(el)) return;
      const text = el.textContent || "";
      if (!hasTranslatableLetter(text)) return;

      const entry = serializeBlock(el);
      if (entry.markup.length > MAX_BLOCK_MARKUP_CHARS) {
        // Very huge monolithic block: fall back safely to its direct text nodes
        addFallbackTextNodes(el, viewportOnly);
        return;
      }
      queuedNodes.add(el);
      const id = nextEntryId++;
      entryById.set(id, entry);
      out.push({ id, text: entry.markup });
    }

    function addFallbackTextNodes(container, vpOnly) {
      const walker = document.createTreeWalker(container, NodeFilter.SHOW_TEXT);
      let node;
      while ((node = walker.nextNode())) {
        if (out.length >= maxItems) break;
        if (queuedNodes.has(node)) continue;
        const val = node.nodeValue;
        if (!val || val.length > MAX_BLOCK_MARKUP_CHARS || !hasTranslatableLetter(val)) continue;
        const parent = node.parentElement;
        if (!parent || isElementSkipped(parent)) continue;
        if (vpOnly && !inViewportRange(parent, vh, vw)) continue;
        queuedNodes.add(node);
        const id = nextEntryId++;
        entryById.set(id, { kind: "text", node, origText: val });
        out.push({ id, text: escapeXmlText(val) });
      }
    }

    function walk(el) {
      if (out.length >= maxItems) return;
      if (queuedNodes.has(el) || isElementSkipped(el)) return;

      // Fast prune: if element has no alphabetic letters at all, skip entire subtree
      if (!hasTranslatableLetter(el.textContent || "")) return;

      const hasBlocks = hasStructuralBlockChild(el);
      if (!hasBlocks) {
        // Atomic leaf block (or inline-only container like <p>, <li>, <h1>, <a>, <div>text <b>bold</b></div>)
        if (BLOCK_TAGS.has(el.tagName) || el.childNodes.length > 0) {
          addBlockEntry(el);
        }
        return;
      }

      // Container has nested structural blocks:
      // 1. Handle any direct non-empty text nodes sitting alongside child blocks
      for (let child = el.firstChild; child && out.length < maxItems; child = child.nextSibling) {
        if (child.nodeType === 3) {
          const val = child.nodeValue;
          if (!queuedNodes.has(child) && val && val.length <= MAX_BLOCK_MARKUP_CHARS && hasTranslatableLetter(val)) {
            if (!viewportOnly || inViewportRange(el, vh, vw)) {
              queuedNodes.add(child);
              const id = nextEntryId++;
              entryById.set(id, { kind: "text", node: child, origText: val });
              out.push({ id, text: escapeXmlText(val) });
            }
          }
        } else if (child.nodeType === 1) {
          if (INLINE_TAGS.has(child.tagName) && !hasStructuralBlockChild(child)) {
            addBlockEntry(child);
          } else {
            walk(child);
          }
        }
      }
    }

    walk(document.body);
    return out;
  }

  // Dedicated zero-XSS recursive tokenizer that recognizes ONLY:
  //   <i id="N">...</i>   and   <x id="N"></x> (or <x id="N"/>)
  // Everything else (including `x < 10` or `Vec<u8>`) is emitted safely as plain decoded TextNode.
  const TAG_RE = /<(\/?)([ix])\b([^>]*)>/gi;

  function buildFragmentFromMarkup(markup, slots) {
    const rootFrag = document.createDocumentFragment();
    const stack = [{ parent: rootFrag, slotIdx: -1 }];
    const usedSlots = new Set();

    let lastIdx = 0;
    let m;
    TAG_RE.lastIndex = 0;

    function pushText(rawSlice) {
      if (!rawSlice) return;
      const decoded = decodeHtmlEntities(rawSlice);
      if (decoded) {
        stack[stack.length - 1].parent.appendChild(document.createTextNode(decoded));
      }
    }

    while ((m = TAG_RE.exec(markup)) !== null) {
      const isClose = m[1] === "/";
      const tag = m[2].toLowerCase();
      const attrs = m[3] || "";

      // Validate that opening tags actually have a numeric id="..." attribute;
      // otherwise treat `<i ...>` as literal text (e.g. math or code).
      if (!isClose) {
        const idMatch = /\bid\s*=\s*(?:"(\d+)"|'(\d+)'|(\d+))/i.exec(attrs);
        if (!idMatch) {
          continue;
        }
        const slotIdx = parseInt(idMatch[1] || idMatch[2] || idMatch[3], 10);
        const slot = slots[slotIdx];

        pushText(markup.slice(lastIdx, m.index));
        lastIdx = TAG_RE.lastIndex;

        if (!slot || usedSlots.has(slotIdx)) {
          continue;
        }

        if (tag === "x" || slot.type === "opaque") {
          usedSlots.add(slotIdx);
          stack[stack.length - 1].parent.appendChild(slot.node);
        } else if (tag === "i" && slot.type === "inline") {
          usedSlots.add(slotIdx);
          // Clear original inline element so we mount translated text directly inside the LIVE element
          while (slot.node.firstChild) slot.node.removeChild(slot.node.firstChild);
          stack[stack.length - 1].parent.appendChild(slot.node);
          stack.push({ parent: slot.node, slotIdx });
        }
      } else {
        // Closing </i> or </x>
        pushText(markup.slice(lastIdx, m.index));
        lastIdx = TAG_RE.lastIndex;
        if (tag === "i" && stack.length > 1) {
          stack.pop();
        }
      }
    }

    pushText(markup.slice(lastIdx));

    // Safety invariant: never silently lose any opaque element (icon, <code>, <img>, <br>)
    // if the translation engine omitted its <x id="N"></x> placeholder.
    for (let idx = 0; idx < slots.length; idx++) {
      const slot = slots[idx];
      if (slot.type === "opaque" && !usedSlots.has(idx)) {
        rootFrag.appendChild(slot.node);
      }
    }

    return rootFrag;
  }

  function applyEntry(entry, translatedMarkup) {
    if (entry.kind === "text") {
      if (!entry.node || !entry.node.isConnected) return false;
      const decoded = decodeHtmlEntities(translatedMarkup);
      if (!decoded) return false;
      entry.node.nodeValue = decoded;
      appliedEntries.push(entry);
      return true;
    }

    if (entry.kind === "block") {
      if (!entry.el || !entry.el.isConnected) return false;
      const frag = buildFragmentFromMarkup(translatedMarkup, entry.slots);
      if (!frag.childNodes.length) return false;
      while (entry.el.firstChild) entry.el.removeChild(entry.el.firstChild);
      entry.el.appendChild(frag);
      appliedEntries.push(entry);
      return true;
    }
    return false;
  }

  async function translateBatch(session, targetLang, segments) {
    if (!segments.length || session !== activeSession) return 0;
    try {
      const resp = await browser.runtime.sendMessage({
        type: "translate_batch",
        targetLang,
        segments
      });
      if (session !== activeSession || !resp || !Array.isArray(resp.translations)) return 0;
      let applied = 0;
      isMutating = true;
      try {
        for (const item of resp.translations) {
          if (!item || typeof item.text !== "string") continue;
          if (item.id === 0) {
            if (originalTitle === null) originalTitle = document.title;
            document.title = decodeHtmlEntities(item.text);
            applied++;
            continue;
          }
          const entry = entryById.get(item.id);
          entryById.delete(item.id);
          if (entry && applyEntry(entry, item.text)) {
            applied++;
          }
        }
      } finally {
        isMutating = false;
      }
      return applied;
    } catch (_) {
      return 0;
    }
  }

  function scheduleMore() {
    if (!activeLang || isMutating || scrollTimer !== null) return;
    scrollTimer = setTimeout(async () => {
      scrollTimer = null;
      if (!activeLang || isMutating) return;
      const session = activeSession;
      const batch = collectBatch(true);
      if (batch.length > 0) {
        await translateBatch(session, activeLang, batch);
      }
    }, 280);
  }

  function stopObservers() {
    if (scrollTimer !== null) {
      clearTimeout(scrollTimer);
      scrollTimer = null;
    }
    if (scrollObserver) {
      scrollObserver.disconnect();
      scrollObserver = null;
    }
    window.removeEventListener("scroll", scheduleMore, { passive: true });
  }

  function restoreOriginal() {
    activeSession++;
    activeLang = null;
    stopObservers();
    isMutating = true;
    try {
      // Restore in reverse order so nested/parent references recover identically
      for (let i = appliedEntries.length - 1; i >= 0; i--) {
        const entry = appliedEntries[i];
        if (entry.kind === "text") {
          if (entry.node && entry.node.isConnected) {
            entry.node.nodeValue = entry.origText;
          }
        } else if (entry.kind === "block") {
          // 1. Restore every inline element's original childNodes first
          for (let j = entry.inlineSnapshots.length - 1; j >= 0; j--) {
            const snap = entry.inlineSnapshots[j];
            while (snap.el.firstChild) snap.el.removeChild(snap.el.firstChild);
            for (const ch of snap.origChildren) snap.el.appendChild(ch);
          }
          // 2. Restore block element's exact original childNodes
          if (entry.el && entry.el.isConnected) {
            while (entry.el.firstChild) entry.el.removeChild(entry.el.firstChild);
            for (const ch of entry.origChildren) entry.el.appendChild(ch);
          }
        }
      }
      if (originalTitle !== null) {
        document.title = originalTitle;
        originalTitle = null;
      }
      if (originalDir !== null && document.documentElement) {
        if (originalDir === "") document.documentElement.removeAttribute("dir");
        else document.documentElement.setAttribute("dir", originalDir);
        originalDir = null;
      }
    } finally {
      isMutating = false;
    }
    appliedEntries.length = 0;
    entryById.clear();
    queuedNodes = new WeakSet();
    return { restored: true };
  }

  async function startTranslation(targetLang) {
    if (activeLang) {
      restoreOriginal();
    }
    const session = ++activeSession;
    activeLang = targetLang;
    const baseLang = (targetLang || "").toLowerCase().split("-")[0];
    if (document.documentElement) {
      if (originalDir === null) originalDir = document.documentElement.getAttribute("dir") || "";
      if (RTL_LANGS.has(baseLang)) {
        document.documentElement.setAttribute("dir", "rtl");
      }
    }

    // 1. Translate visible viewport blocks + document.title first for instant reading
    const first = collectBatch(true);
    if (document.title && hasTranslatableLetter(document.title)) {
      if (originalTitle === null) originalTitle = document.title;
      first.unshift({ id: 0, text: escapeXmlText(originalTitle) });
    }
    let total = await translateBatch(session, targetLang, first);
    if (session !== activeSession) return { ok: false };

    // 2. Background passes for off-screen blocks (up to 4 passes so long articles load completely)
    for (let pass = 0; pass < 4 && session === activeSession; pass++) {
      const more = collectBatch(false);
      if (!more.length) break;
      total += await translateBatch(session, targetLang, more);
    }

    // 3. Watch scrolling and dynamic DOM additions while translation is active
    if (session === activeSession && !scrollObserver && document.body) {
      window.addEventListener("scroll", scheduleMore, { passive: true });
      scrollObserver = new MutationObserver(() => {
        if (!isMutating) scheduleMore();
      });
      scrollObserver.observe(document.body, { childList: true, subtree: true });
    }
    return { ok: true, count: total, targetLang };
  }

  browser.runtime.onMessage.addListener((msg) => {
    if (!msg || typeof msg !== "object") return undefined;
    if (msg.type === "quell_translate_start" && typeof msg.targetLang === "string") {
      return startTranslation(msg.targetLang);
    }
    if (msg.type === "quell_translate_restore") {
      return Promise.resolve(restoreOriginal());
    }
    if (msg.type === "quell_translate_status") {
      return Promise.resolve({ active: Boolean(activeLang), targetLang: activeLang });
    }
    return undefined;
  });
})();
