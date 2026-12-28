"use strict";

// Quell Rust Inline Page Translator (zero idle overhead: touches ZERO DOM until activated).
// Walks visible text nodes, prioritizes viewport first, observes scrolling for dynamic pages,
// preserves exact original text in WeakMap for instant 1-tap restore without losing logins/SPA state.
(() => {
  if (window !== window.top || !(document instanceof HTMLDocument)) return;
  const proto = (location.protocol || "").toLowerCase();
  if (proto !== "https:" && proto !== "http:") return;

  const SKIP_TAGS = new Set([
    "SCRIPT", "STYLE", "NOSCRIPT", "TEMPLATE", "CODE", "PRE", "KBD", "SAMP", "VAR",
    "TEXTAREA", "INPUT", "SELECT", "OPTION", "SVG", "MATH", "CANVAS", "IFRAME"
  ]);

  let activeSession = 0;
  let activeLang = null;
  let originalTitle = null;
  let nextNodeId = 1;
  let scrollObserver = null;
  let scrollTimer = null;

  // Map<id, TextNode> for current translation session; WeakMap<TextNode, originalText> for restore
  const nodeById = new Map();
  const originals = new WeakMap();
  const translatedNodes = new Set();
  let queuedNodes = new WeakSet();

  function isSkippedElement(el) {
    let cur = el;
    while (cur && cur.nodeType === 1) {
      if (SKIP_TAGS.has(cur.tagName)) return true;
      const tr = cur.getAttribute("translate");
      if (tr && tr.toLowerCase() === "no") return true;
      if (cur.classList && cur.classList.contains("notranslate")) return true;
      if (cur.isContentEditable) return true;
      cur = cur.parentElement;
    }
    return false;
  }

  function hasTranslatableLetter(str) {
    if (!str || str.length > 4000) return false;
    const t = str.trim();
    if (!t) return false;
    return /\p{L}/u.test(t);
  }

  function collectBatch(viewportOnly) {
    if (!document.body) return [];
    const vh = window.innerHeight || 900;
    const vw = window.innerWidth || 420;
    const out = [];
    const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
    let node;
    while ((node = walker.nextNode())) {
      if (out.length >= 160) break;
      if (queuedNodes.has(node)) continue;
      const val = node.nodeValue;
      if (!hasTranslatableLetter(val)) continue;
      const parent = node.parentElement;
      if (!parent || isSkippedElement(parent)) continue;
      if (viewportOnly) {
        const r = parent.getBoundingClientRect();
        if (r.width === 0 && r.height === 0) continue;
        if (r.bottom < -vh * 0.5 || r.top > vh * 1.8 || r.right < 0 || r.left > vw * 1.5) continue;
      }
      if (!originals.has(node)) originals.set(node, val);
      const id = nextNodeId++;
      nodeById.set(id, node);
      queuedNodes.add(node);
      out.push({ id, text: originals.get(node) });
    }
    return out;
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
      for (const item of resp.translations) {
        if (!item || typeof item.text !== "string") continue;
        if (item.id === 0) {
          if (originalTitle === null) originalTitle = document.title;
          document.title = item.text;
          applied++;
          continue;
        }
        const node = nodeById.get(item.id);
        if (node && node.isConnected) {
          node.nodeValue = item.text;
          translatedNodes.add(node);
          applied++;
        }
        nodeById.delete(item.id);
      }
      return applied;
    } catch (_) {
      return 0;
    }
  }

  function scheduleMore() {
    if (!activeLang || scrollTimer !== null) return;
    scrollTimer = setTimeout(async () => {
      scrollTimer = null;
      if (!activeLang) return;
      const session = activeSession;
      const batch = collectBatch(true);
      if (batch.length > 0) {
        await translateBatch(session, activeLang, batch);
      }
    }, 260);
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
    for (const node of translatedNodes) {
      const orig = originals.get(node);
      if (orig !== undefined && node.isConnected) {
        node.nodeValue = orig;
      }
    }
    translatedNodes.clear();
    nodeById.clear();
    queuedNodes = new WeakSet();
    if (originalTitle !== null) {
      document.title = originalTitle;
      originalTitle = null;
    }
    return { restored: true };
  }

  async function startTranslation(targetLang) {
    if (activeLang && activeLang !== targetLang) {
      restoreOriginal();
    }
    const session = ++activeSession;
    activeLang = targetLang;

    // 1. Translate visible viewport + document.title first for instant visual feedback
    const first = collectBatch(true);
    if (document.title && hasTranslatableLetter(document.title)) {
      if (originalTitle === null) originalTitle = document.title;
      first.unshift({ id: 0, text: originalTitle });
    }
    let total = await translateBatch(session, targetLang, first);
    if (session !== activeSession) return { ok: false };

    // 2. Follow up with one background pass for off-screen content (up to 320 more nodes)
    for (let pass = 0; pass < 2 && session === activeSession; pass++) {
      const more = collectBatch(false);
      if (!more.length) break;
      total += await translateBatch(session, targetLang, more);
    }

    // 3. Watch scrolling and dynamic DOM additions while translation is active
    if (session === activeSession && !scrollObserver && document.body) {
      window.addEventListener("scroll", scheduleMore, { passive: true });
      scrollObserver = new MutationObserver(() => scheduleMore());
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
