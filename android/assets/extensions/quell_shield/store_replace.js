"use strict";

(function () {
  if (window.top !== window) return;
  const host = (window.location.hostname || "").toLowerCase();
  const isAmo = host === "addons.mozilla.org";
  const isCws = host === "chromewebstore.google.com";
  if ((!isAmo && !isCws) || window.location.protocol !== "https:" || window.location.port) return;

  const AMO_RE = /^\/(?:[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*\/)?(?:android|firefox)\/addon\/([A-Za-z0-9_.-]{1,100})\/?$/;
  const CWS_RE = /^\/detail\/(?:[A-Za-z0-9_.%-]+\/)?([a-p]{32})\/?$/;
  const BTN_ATTR = "data-quell-install";
  const HIDDEN_ATTR = "data-quell-hidden";
  const ORIG_DISPLAY_ATTR = "data-quell-orig-display";
  const ORIG_DISPLAY_PRIO_ATTR = "data-quell-orig-display-prio";
  const HOOK_ATTR = "data-quell-hooked";
  const PREHIDE_ID = "quell-store-prehide";
  const STYLE_ID = "quell-store-btn-style";

  const AMO_TEXT_RE = /(?:добавить в firefox|установить в firefox|загрузить firefox|скачать firefox|получить firefox|загрузите firefox|получите firefox|только в firefox|нужен firefox|add to firefox|download firefox|get firefox|only with firefox)/i;
  const CWS_EXACT_RE = /^(?:установить|установить на компьютер|добавить в chrome|добавить|add to chrome|switch to chrome|get chrome|download chrome|install on desktop|перейти на chrome|скачать chrome|установить chrome|загрузить chrome|доступно в chrome|available on chrome)$/i;
  const CWS_CONTAINS_RE = /(?:установить на компьютер|добавить в chrome|перейти на chrome|скачать chrome|установить chrome|загрузить chrome|доступно в chrome|add to chrome|switch to chrome|get chrome|download chrome|available on chrome|install on desktop)/i;
  const EXCLUDE_TEXT_RE = /(?:войти|sign in|log in|поделиться|share|пожаловаться|report|оценить|review|отзыв|удалить|remove|убрать|найти|search|меню|menu|далее|назад|подробнее|learn more|политика|privacy|условия|terms|справка|help|поддержка|support|создать|create)/i;

  const origSnapshots = new WeakMap();
  const replacedPairs = new Map();
  const ownedButtons = new WeakSet();

  let currentKey = null;
  let lastPath = "";
  let lastReportedReplaced = null;
  let lastReportedKey = null;
  let scanScheduled = false;
  let storeState = null;
  let stateSeq = 0;
  let lastForcedStatusAt = 0;
  let lastReadyAt = 0;
  let prehideTimer = null;

  function normalizePath(pathname) {
    return (pathname || "").replace(/\/+$/, "") || "/";
  }

  function hasActiveReplacement() {
    for (const [orig, btn] of replacedPairs) {
      if (
        !orig || !btn ||
        !ownedButtons.has(btn) ||
        !orig.isConnected || !btn.isConnected ||
        btn.nextElementSibling !== orig
      ) {
        replacedPairs.delete(orig);
      }
    }
    return replacedPairs.size > 0;
  }

  function requestStoreState(reqKey, bypassThrottle) {
    if (!reqKey) return;
    const now = Date.now();
    if (!bypassThrottle && now - lastReadyAt < 200) return;
    lastReadyAt = now;
    const seqBefore = stateSeq;
    safeSend({ type: "store_page_ready", href: window.location.href }).then((res) => {
      if (currentKey !== reqKey || stateSeq !== seqBefore) return;
      if (res && res.dropped) {
        lastReportedKey = null;
        return;
      }
      if (res && res.state && res.state.key === reqKey) {
        storeState = res.state;
        refreshExistingButtons();
      }
    });
  }

  function parseListingKey(pathname) {
    if (!pathname) return null;
    if (isAmo) {
      const m = AMO_RE.exec(pathname);
      if (!m) return null;
      const slug = m[1].toLowerCase();
      if (slug === "." || slug.includes("..")) return null;
      return "amo:" + slug;
    }
    if (isCws) {
      const lower = pathname.toLowerCase();
      if (lower.includes("%2f") || lower.includes("%5c")) return null;
      const m = CWS_RE.exec(pathname);
      if (!m) return null;
      return "crx:" + m[1];
    }
    return null;
  }

  function safeSend(msg) {
    try {
      return browser.runtime.sendMessage(msg).catch(() => undefined);
    } catch (_) {
      return Promise.resolve(undefined);
    }
  }

  function ensureBaseStyle() {
    if (document.getElementById(STYLE_ID)) return;
    const style = document.createElement("style");
    style.id = STYLE_ID;
    style.textContent =
      "button[" + BTN_ATTR + "='1']{transition:filter 120ms ease,opacity 120ms ease;}" +
      "button[" + BTN_ATTR + "='1']:not(:disabled):active{filter:brightness(0.92);}" +
      "button[" + BTN_ATTR + "='1']:focus-visible{outline:2px solid currentColor;outline-offset:2px;}";
    (document.head || document.documentElement)?.appendChild(style);
  }

  function setPrehideActive(active) {
    if (prehideTimer !== null) {
      clearTimeout(prehideTimer);
      prehideTimer = null;
    }
    const existing = document.getElementById(PREHIDE_ID);
    if (!active) {
      existing?.remove();
      return;
    }
    if (isAmo && !existing) {
      const style = document.createElement("style");
      style.id = PREHIDE_ID;
      // Avoid a blue "Добавить в Firefox" flash while the DOM mounts.
      // Failsafe timeout restores visibility if store markup ever changes.
      style.textContent =
        ".AMInstallButton-button,.InstallButtonWrapper a,.InstallButtonWrapper button," +
        ".GetFirefoxButton-button,a[href*='/downloads/file/']{visibility:hidden !important;}";
      (document.head || document.documentElement)?.appendChild(style);
      prehideTimer = setTimeout(() => setPrehideActive(false), 2500);
    }
  }

  function isVisibleBox(el) {
    if (!el || !el.isConnected) return false;
    if (el.getAttribute(HIDDEN_ATTR) === "1") return true;
    const rect = el.getBoundingClientRect();
    if (rect.width < 64 || rect.height < 26 || rect.height > 104) return false;
    const cs = window.getComputedStyle(el);
    if (cs.opacity === "0") return false;
    return true;
  }

  function labelOf(el) {
    return ((el.innerText || el.textContent || "") + " " + (el.getAttribute("aria-label") || ""))
      .replace(/\s+/g, " ")
      .trim();
  }

  function isSafeButtonCandidate(el) {
    if (!el || el.nodeType !== 1) return false;
    if (el.hasAttribute(BTN_ATTR)) return false;
    if (el.closest("nav, footer, [role='dialog'], [role='menu'], [role='listbox']")) return false;
    const siteHeader = el.closest("header");
    if (siteHeader && !siteHeader.closest("main") && siteHeader.querySelector("input, [type='search']")) {
      return false;
    }
    if (el.querySelector("h1, h2, h3, p, article, section, form")) return false;
    const txt = labelOf(el);
    if (!txt || txt.length > 72) return false;
    return true;
  }

  function findAmoButtons() {
    const found = new Set();
    const primary = document.querySelectorAll(
      ".AMInstallButton-button, .InstallButtonWrapper button, .InstallButtonWrapper a, " +
        ".GetFirefoxButton-button, a[href*='/downloads/file/'], button[class*='InstallButton'], " +
        "a[class*='InstallButton'], a[href*='mozilla.org/firefox/new'], a[href*='play.google.com/store/apps/details?id=org.mozilla.firefox']"
    );
    for (const el of primary) {
      if (!isSafeButtonCandidate(el) || !isVisibleBox(el)) continue;
      const txt = labelOf(el);
      if (el.matches(".AMInstallButton-button, a[href*='/downloads/file/']") || AMO_TEXT_RE.test(txt) || !EXCLUDE_TEXT_RE.test(txt)) {
        found.add(el);
      }
    }
    if (found.size > 0) return Array.from(found);

    const candidates = document.querySelectorAll("a, button, [role='button']");
    for (const el of candidates) {
      if (!isSafeButtonCandidate(el) || !isVisibleBox(el)) continue;
      const txt = labelOf(el);
      if (txt.length <= 64 && AMO_TEXT_RE.test(txt) && !EXCLUDE_TEXT_RE.test(txt)) {
        found.add(el);
      }
    }
    return Array.from(found);
  }

  function findCwsButtons() {
    const found = new Set();
    const candidates = document.querySelectorAll("button, a[role='button'], [role='button'], a[href*='google.com/chrome']");
    for (const el of candidates) {
      if (!isSafeButtonCandidate(el) || !isVisibleBox(el)) continue;
      const rawText = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
      const aria = (el.getAttribute("aria-label") || "").replace(/\s+/g, " ").trim();
      if (EXCLUDE_TEXT_RE.test(rawText) || (aria && EXCLUDE_TEXT_RE.test(aria))) continue;
      const matches =
        CWS_EXACT_RE.test(rawText) ||
        CWS_EXACT_RE.test(aria) ||
        (rawText.length <= 48 && CWS_CONTAINS_RE.test(rawText)) ||
        (aria.length <= 48 && CWS_CONTAINS_RE.test(aria));
      if (!matches) continue;
      let nested = false;
      for (const existing of found) {
        if (existing.contains(el)) {
          found.delete(existing);
        } else if (el.contains(existing)) {
          nested = true;
          break;
        }
      }
      if (!nested) found.add(el);
    }
    return Array.from(found);
  }

  function parseRgb(colorStr) {
    if (!colorStr) return null;
    const m = /^rgba?\(\s*(\d+),\s*(\d+),\s*(\d+)(?:,\s*([0-9.]+))?\s*\)$/i.exec(colorStr.trim());
    if (m) {
      return { r: Number(m[1]), g: Number(m[2]), b: Number(m[3]), a: m[4] === undefined ? 1 : Number(m[4]) };
    }
    return null;
  }

  function luminance(rgb) {
    if (!rgb) return 0;
    return (0.2126 * rgb.r + 0.7152 * rgb.g + 0.0722 * rgb.b) / 255;
  }

  function effectiveBgLuminance(el) {
    let cur = el;
    while (cur && cur.nodeType === 1) {
      const bg = parseRgb(window.getComputedStyle(cur).backgroundColor);
      if (bg && bg.a >= 0.6) return luminance(bg);
      cur = cur.parentElement;
    }
    return isAmo ? 0.1 : 1;
  }

  function isUnstyledDefault(snap) {
    if (!snap) return true;
    const rgb = parseRgb(snap.backgroundColor);
    if (!rgb || rgb.a < 0.1) return snap.backgroundImage === "none";
    // Default UA button gray or transparent white before store CSS finishes loading
    return (rgb.r === 239 && rgb.g === 239 && rgb.b === 239) ||
      (rgb.r === 240 && rgb.g === 240 && rgb.b === 240) ||
      (rgb.r === 255 && rgb.g === 255 && rgb.b === 255);
  }

  function captureSnapshot(orig, force) {
    if (!force && origSnapshots.has(orig)) return origSnapshots.get(orig);
    if (!force && orig.getAttribute(HIDDEN_ATTR) === "1") return null;
    const wasHidden = orig.getAttribute(HIDDEN_ATTR) === "1";
    const prevDisplay = wasHidden ? orig.style.getPropertyValue("display") : "";
    const prevPrio = wasHidden ? orig.style.getPropertyPriority("display") : "";
    const prevVis = wasHidden ? orig.style.getPropertyValue("visibility") : "";
    if (wasHidden) {
      orig.style.setProperty("visibility", "hidden", "important");
      if (orig.getAttribute(ORIG_DISPLAY_ATTR)) {
        orig.style.setProperty("display", orig.getAttribute(ORIG_DISPLAY_ATTR), orig.getAttribute(ORIG_DISPLAY_PRIO_ATTR) || "");
      } else {
        orig.style.removeProperty("display");
      }
    }
    const cs = window.getComputedStyle(orig);
    const rect = orig.getBoundingClientRect();
    const parentRect = orig.parentElement ? orig.parentElement.getBoundingClientRect() : null;
    if (wasHidden) {
      orig.style.setProperty("display", prevDisplay || "none", prevPrio || "important");
      if (prevVis) orig.style.setProperty("visibility", prevVis);
      else orig.style.removeProperty("visibility");
    }
    const bgParsed = parseRgb(cs.backgroundColor);
    const hasBg = (bgParsed && bgParsed.a > 0.1) || (cs.backgroundImage && cs.backgroundImage !== "none");
    const fullWidth = Boolean(
      cs.display === "block" ||
        (parentRect && parentRect.width > 0 && rect.width >= parentRect.width * 0.72)
    );
    const snap = {
      width: fullWidth ? "100%" : (rect.width >= 96 ? Math.round(rect.width) + "px" : "auto"),
      minWidth: rect.width >= 96 ? Math.min(Math.round(rect.width), 320) + "px" : "180px",
      height: rect.height >= 36 ? Math.round(rect.height) + "px" : "44px",
      margin: cs.margin || "0",
      paddingTop: cs.paddingTop || "10px",
      paddingRight: cs.paddingRight || "20px",
      paddingBottom: cs.paddingBottom || "10px",
      paddingLeft: cs.paddingLeft || "20px",
      borderRadius: cs.borderRadius || (isAmo ? "4px" : "9999px"),
      border: cs.border && !cs.border.startsWith("0px") ? cs.border : "none",
      backgroundColor: hasBg ? cs.backgroundColor : (isAmo ? "#0060df" : "#0b57d0"),
      backgroundImage: cs.backgroundImage && cs.backgroundImage !== "none" ? cs.backgroundImage : "none",
      color: cs.color || "#ffffff",
      boxShadow: cs.boxShadow && cs.boxShadow !== "none" ? cs.boxShadow : "none",
      fontFamily: cs.fontFamily || "system-ui, -apple-system, sans-serif",
      fontSize: cs.fontSize || "14px",
      fontWeight: cs.fontWeight || "600",
      lineHeight: cs.lineHeight || "1.2",
      letterSpacing: cs.letterSpacing || "normal",
      textTransform: cs.textTransform || "none",
      alignSelf: cs.alignSelf || "auto",
      flex: cs.flex || "none",
      pageLum: effectiveBgLuminance(orig.parentElement)
    };
    if (!isUnstyledDefault(snap) || !origSnapshots.has(orig)) {
      origSnapshots.set(orig, snap);
    }
    return snap;
  }

  function stateForCurrentKey() {
    if (storeState && storeState.key === currentKey) {
      return storeState;
    }
    return {
      key: currentKey,
      label: "Установить в Quell",
      enabled: false,
      status: "pending"
    };
  }

  function styleQuellButton(btn, orig) {
    ensureBaseStyle();
    const st = stateForCurrentKey();
    const snap = orig ? (origSnapshots.get(orig) || captureSnapshot(orig, false)) : null;
    const labelText = st.label || "Установить в Quell";
    const statusText = st.status || "ready";
    const isDisabled = st.enabled === false;
    const isInstalledDanger = statusText === "installed" || statusText === "uninstalling";
    const pageLum = snap ? snap.pageLum : effectiveBgLuminance(btn.parentElement);

    const bgColor = isInstalledDanger
      ? (pageLum > 0.65 ? "#fce8e6" : "#3c1f24")
      : (isCws ? "#0b57d0" : (snap ? snap.backgroundColor : "#0060df"));
    const bgImage = isInstalledDanger || isCws ? "none" : (snap ? snap.backgroundImage : "none");
    const fgColor = isInstalledDanger
      ? (pageLum > 0.65 ? "#b3261e" : "#ff9aa2")
      : (isCws || !snap ? "#ffffff" : snap.color);
    const borderCss = isInstalledDanger
      ? (pageLum > 0.65 ? "1px solid rgba(179,38,30,0.24)" : "1px solid rgba(255,154,162,0.34)")
      : (snap ? snap.border : "none");

    const widthVal = snap ? snap.width : "100%";
    const minW = snap ? snap.minWidth : "180px";
    const h = snap ? snap.height : "44px";
    const radius = snap ? snap.borderRadius : (isAmo ? "4px" : "9999px");

    const css = [
      "display:inline-flex",
      "align-items:center",
      "justify-content:center",
      "box-sizing:border-box",
      "width:" + widthVal,
      "min-width:" + minW,
      "max-width:100%",
      "min-height:" + h,
      "margin:" + (snap ? snap.margin : "0"),
      "padding:" + (snap
        ? snap.paddingTop + " " + snap.paddingRight + " " + snap.paddingBottom + " " + snap.paddingLeft
        : "10px 20px"),
      "border-radius:" + radius,
      "border:" + borderCss,
      "background-color:" + bgColor,
      "background-image:" + bgImage,
      "color:" + fgColor,
      "box-shadow:" + (isInstalledDanger ? "none" : (snap ? snap.boxShadow : "none")),
      "font-family:" + (snap ? snap.fontFamily : "system-ui, -apple-system, sans-serif"),
      "font-size:" + (snap ? snap.fontSize : "14px"),
      "font-weight:" + (snap ? snap.fontWeight : "600"),
      "line-height:" + (snap ? snap.lineHeight : "1.2"),
      "letter-spacing:" + (snap ? snap.letterSpacing : "normal"),
      "text-transform:" + (snap ? snap.textTransform : "none"),
      "text-decoration:none",
      "text-align:center",
      "white-space:nowrap",
      "align-self:" + (snap ? snap.alignSelf : "auto"),
      "flex:" + (snap ? snap.flex : "none"),
      "cursor:" + (isDisabled ? "default" : "pointer"),
      "opacity:" + (isDisabled ? "0.72" : "1"),
      "appearance:none",
      "-webkit-appearance:none",
      "vertical-align:middle",
      "pointer-events:auto",
      "position:relative",
      "z-index:2"
    ].join(";");

    // Avoid redundant DOM mutations so MutationObserver never loops.
    if (btn.textContent !== labelText) btn.textContent = labelText;
    if (btn.disabled !== isDisabled) btn.disabled = isDisabled;
    if (btn.getAttribute("data-quell-status") !== statusText) btn.setAttribute("data-quell-status", statusText);
    if (btn.getAttribute("aria-label") !== labelText) btn.setAttribute("aria-label", labelText);
    if (btn.getAttribute("data-quell-css") !== css) {
      btn.setAttribute("data-quell-css", css);
      btn.style.cssText = css;
    }
  }

  function restoreAllReplaced() {
    setPrehideActive(false);
    replacedPairs.clear();
    const hidden = document.querySelectorAll("[" + HIDDEN_ATTR + "='1']");
    for (const el of hidden) {
      const origDisplay = el.getAttribute(ORIG_DISPLAY_ATTR) || "";
      const origPrio = el.getAttribute(ORIG_DISPLAY_PRIO_ATTR) || "";
      if (origDisplay) {
        el.style.setProperty("display", origDisplay, origPrio);
      } else {
        el.style.removeProperty("display");
      }
      el.removeAttribute(HIDDEN_ATTR);
      el.removeAttribute(ORIG_DISPLAY_ATTR);
      el.removeAttribute(ORIG_DISPLAY_PRIO_ATTR);
    }
    const btns = document.querySelectorAll("button[" + BTN_ATTR + "='1']");
    for (const btn of btns) {
      btn.remove();
    }
  }

  function requestStoreAction(btn) {
    const state = stateForCurrentKey();
    if (!btn || !ownedButtons.has(btn) || btn.disabled || !state.enabled || parseListingKey(location.pathname) !== currentKey) return;
    if (btn.textContent !== state.label || btn.getAttribute("data-quell-status") !== state.status) return;
    if (state.status !== "ready" && state.status !== "installed") return;
    safeSend({
      type: "store_install_click",
      action: state.status === "installed" ? "remove" : "install",
      href: window.location.href
    });
  }

  function hookOriginalClick(el) {
    if (el.getAttribute(HOOK_ATTR) === "1") return;
    el.setAttribute(HOOK_ATTR, "1");
    el.addEventListener(
      "click",
      (ev) => {
        if (el.getAttribute(HIDDEN_ATTR) !== "1" || !currentKey) return;
        ev.preventDefault();
        ev.stopPropagation();
        ev.stopImmediatePropagation();
        if (!ev.isTrusted || stateForCurrentKey().enabled === false) return;
        requestStoreAction(el.previousElementSibling);
      },
      true
    );
  }

  function replaceButton(orig) {
    const parent = orig.parentNode;
    if (!parent) return false;
    // Capture original store button style before hiding it.
    captureSnapshot(orig);
    let btn = orig.previousElementSibling;
    if (!btn || !ownedButtons.has(btn)) {
      btn = document.createElement("button");
      btn.type = "button";
      btn.setAttribute(BTN_ATTR, "1");
      ownedButtons.add(btn);
      btn.addEventListener("click", (ev) => {
        ev.preventDefault();
        ev.stopPropagation();
        if (!ev.isTrusted || btn.disabled) return;
        requestStoreAction(btn);
      });
      styleQuellButton(btn, orig);
      parent.insertBefore(btn, orig);
    } else {
      styleQuellButton(btn, orig);
    }
    if (orig.getAttribute(HIDDEN_ATTR) !== "1") {
      orig.setAttribute(ORIG_DISPLAY_ATTR, orig.style.getPropertyValue("display") || "");
      orig.setAttribute(ORIG_DISPLAY_PRIO_ATTR, orig.style.getPropertyPriority("display") || "");
      orig.setAttribute(HIDDEN_ATTR, "1");
    }
    orig.style.setProperty("display", "none", "important");
    replacedPairs.set(orig, btn);
    hookOriginalClick(orig);
    return true;
  }

  function refreshExistingButtons(forceResnap) {
    const btns = document.querySelectorAll("button[" + BTN_ATTR + "='1']");
    for (const btn of btns) {
      const orig = btn.nextElementSibling && btn.nextElementSibling.getAttribute(HIDDEN_ATTR) === "1"
        ? btn.nextElementSibling
        : null;
      if (orig && (forceResnap || isUnstyledDefault(origSnapshots.get(orig)))) {
        captureSnapshot(orig, true);
      }
      styleQuellButton(btn, orig);
    }
  }

  function reportStatus(replaced, force) {
    if (document.visibilityState !== "visible") return;
    const now = Date.now();
    if (force) {
      if (lastReportedKey === currentKey && lastReportedReplaced === replaced && now - lastForcedStatusAt < 200) {
        return;
      }
      lastForcedStatusAt = now;
    } else if (lastReportedKey === currentKey && lastReportedReplaced === replaced) {
      return;
    }
    lastReportedKey = currentKey;
    lastReportedReplaced = replaced;
    safeSend({ type: "store_button_status", replaced: Boolean(replaced), href: window.location.href });
  }

  function scan() {
    scanScheduled = false;
    const path = window.location.pathname || "";
    const normPath = normalizePath(path);
    const key = parseListingKey(path);
    if (normPath !== lastPath || key !== currentKey) {
      lastPath = normPath;
      currentKey = key;
      lastReportedKey = null;
      lastReportedReplaced = null;
      restoreAllReplaced();
      if (key) {
        setPrehideActive(true);
        requestStoreState(key, true);
      }
    }

    if (!key) {
      return;
    }

    const existingBtns = document.querySelectorAll("button[" + BTN_ATTR + "='1']");
    for (const btn of existingBtns) {
      const sib = btn.nextElementSibling;
      if (!sib || sib.getAttribute(HIDDEN_ATTR) !== "1") {
        btn.remove();
      }
    }

    const targets = isAmo ? findAmoButtons() : findCwsButtons();
    for (const orig of targets) {
      if (orig.getAttribute(HIDDEN_ATTR) === "1") {
        const existing = orig.previousElementSibling;
        if (existing && ownedButtons.has(existing)) {
          orig.style.setProperty("display", "none", "important");
          replacedPairs.set(orig, existing);
          styleQuellButton(existing, orig);
          continue;
        }
      }
      replaceButton(orig);
    }
    const ok = hasActiveReplacement();
    if (ok) {
      setPrehideActive(false);
    }
    reportStatus(ok, false);
  }

  function scheduleImmediateScan() {
    if (scanScheduled) return;
    scanScheduled = true;
    requestAnimationFrame(scan);
  }

  browser.runtime.onMessage.addListener((msg, sender) => {
    if (!msg || !sender || sender.id !== browser.runtime.id) return undefined;
    if (msg.type === "store_state" && msg.state && typeof msg.state === "object") {
      if (msg.state.key === "" || msg.state.key === currentKey) {
        stateSeq += 1;
        storeState = msg.state;
        refreshExistingButtons();
        if (currentKey && msg.state.key === currentKey && hasActiveReplacement()) {
          reportStatus(true, true);
        }
      }
    } else if (msg.type === "store_rescan") {
      lastReportedKey = null;
      scheduleImmediateScan();
    }
    return undefined;
  });

  // Pre-hide immediately at document_start on store listing URLs so there is zero flash.
  const initialKey = parseListingKey(window.location.pathname || "");
  if (initialKey) {
    currentKey = initialKey;
    lastPath = normalizePath(window.location.pathname || "");
    setPrehideActive(true);
    requestStoreState(initialKey, true);
  }

  const observer = new MutationObserver((records) => {
    let relevant = false;
    for (let i = 0; i < records.length; i++) {
      const t = records[i].target;
      if (t && t.nodeType === 1 && (t.hasAttribute(BTN_ATTR) || (t.closest && t.closest("[" + BTN_ATTR + "='1']")))) {
        continue;
      }
      relevant = true;
      break;
    }
    if (relevant) scheduleImmediateScan();
  });
  observer.observe(document.documentElement || document, { childList: true, subtree: true });

  document.addEventListener("DOMContentLoaded", () => {
    if (currentKey && (!storeState || storeState.key !== currentKey)) requestStoreState(currentKey, true);
    scan();
    refreshExistingButtons(false);
  }, { once: true });
  window.addEventListener("load", () => {
    if (currentKey && (!storeState || storeState.key !== currentKey)) requestStoreState(currentKey, true);
    scan();
    refreshExistingButtons(true);
  }, { once: true });
  window.addEventListener("popstate", () => scheduleImmediateScan());
  window.addEventListener("hashchange", () => scheduleImmediateScan());
  window.addEventListener("pageshow", (ev) => {
    lastReportedKey = null;
    if (ev && ev.persisted && currentKey) {
      requestStoreState(currentKey, true);
    }
    scheduleImmediateScan();
  });
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible" && currentKey) {
      lastReportedKey = null;
      requestStoreState(currentKey, true);
      scan();
    }
  });

  scan();
})();
