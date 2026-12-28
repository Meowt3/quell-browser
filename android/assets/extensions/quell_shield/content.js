"use strict";

// Quell Shield v2 Content Layer (uBlock Origin / Brave Shields architecture):
// 1. Immediate cosmetic CSS injection (global + domain-scoped + native :has() rules).
// 2. Active blocked-element collapsing (`collapse_elements`) + empty dark wrapper collapse
//    so blocked ad iframes/images never leave empty black rectangles behind.
// 3. Invisible full-screen click-hijack overlay neutralizer (top frame only).
// 4. CSP-safe page-world `window.open` popunder defuser using Gecko Xray `exportFunction`.
(function () {
  if (!window.location || !window.location.hostname) return;
  const isTopFrame = window === window.top;
  const pageHost = window.location.hostname.toLowerCase().replace(/\.+$/, "").replace(/^www\./, "");

  // Never install behavioral popunder/overlay guards on auth/payment origins
  const SAFE_AUTH_HOSTS = new Set([
    "accounts.google.com",
    "accounts.firefox.com",
    "oauth.accounts.firefox.com",
    "login.microsoftonline.com",
    "appleid.apple.com",
    "github.com",
    "id.vk.com",
    "passport.yandex.ru"
  ]);
  const skipBehavioral = SAFE_AUTH_HOSTS.has(pageHost);

  let shieldActive = false;
  let popupHostSet = new Set();

  const AD_LABEL_RE = /^(ad|ads|adv|advertisement|sponsored|promo|реклама|промо|партнёрский материал|18\+|×|x|\s|\W)*$/i;
  const WRAPPER_TAGS = new Set(["DIV", "SECTION", "ASIDE", "INS", "A", "SPAN", "CENTER", "FIGURE", "LI", "ARTICLE"]);
  const CONTENT_MEDIA_SELECTOR = "video, audio, canvas, input, textarea, select, form, button, table, h1, h2, h3";

  function hostMatchesSet(host, set) {
    if (!host || set.size === 0) return false;
    let cur = host.toLowerCase().replace(/\.+$/, "");
    while (cur) {
      if (set.has(cur)) return true;
      const dot = cur.indexOf(".");
      if (dot === -1) return false;
      cur = cur.slice(dot + 1);
    }
    return false;
  }

  function extractHostSafe(rawUrl) {
    if (!rawUrl || typeof rawUrl !== "string") return "";
    try {
      return new URL(rawUrl, window.location.href).hostname.toLowerCase().replace(/\.+$/, "");
    } catch (_) {
      return "";
    }
  }

  function hideElementHard(el) {
    if (!el || el.nodeType !== 1 || el.dataset.quellCollapsed === "1") return;
    el.dataset.quellCollapsed = "1";
    el.style.setProperty("display", "none", "important");
    el.style.setProperty("visibility", "hidden", "important");
    el.style.setProperty("height", "0", "important");
    el.style.setProperty("min-height", "0", "important");
    el.style.setProperty("max-height", "0", "important");
    el.style.setProperty("margin", "0", "important");
    el.style.setProperty("padding", "0", "important");
    el.style.setProperty("border", "0", "important");
  }

  // Walks up 1..3 ancestor wrappers and collapses empty dark ad boxes left behind
  // after an ad <iframe> or <img> was blocked (uBlock Origin Element Collapsing).
  // Strictly preserves any container holding lazy-loading images, real media, or same-site links.
  function collapseEmptyAdWrappers(startEl) {
    let cur = startEl ? startEl.parentElement : null;
    for (let depth = 0; depth < 3 && cur && cur !== document.body && cur !== document.documentElement; depth++) {
      if (!WRAPPER_TAGS.has(cur.tagName)) break;
      if (cur.id === "content" || cur.id === "main" || cur.id === "app" || cur.id === "root") break;
      // Never touch gallery grids or containers with more than 3 direct child elements
      if (cur.children.length > 3) break;
      // Do not collapse if wrapper holds real interactive/media content
      if (cur.querySelector(CONTENT_MEDIA_SELECTOR)) break;
      // Do not collapse if wrapper holds ANY non-collapsed image/picture/iframe/svg (even if still lazy-loading!)
      let hasRealChild = false;
      const mediaNodes = cur.querySelectorAll("img, iframe, svg, picture");
      for (let i = 0; i < mediaNodes.length; i++) {
        const m = mediaNodes[i];
        if (!m.dataset || m.dataset.quellCollapsed !== "1") {
          hasRealChild = true;
          break;
        }
      }
      if (hasRealChild) break;
      // Never collapse a container holding any same-site navigation link (e.g. manga cover link!)
      const links = cur.querySelectorAll("a[href]");
      for (let i = 0; i < links.length; i++) {
        const a = links[i];
        if (a.dataset && a.dataset.quellCollapsed === "1") continue;
        const lh = extractHostSafe(a.getAttribute("href") || "");
        if (!lh || lh === pageHost || lh.endsWith("." + pageHost)) {
          hasRealChild = true;
          break;
        }
      }
      if (hasRealChild) break;
      // Check remaining visible text: collapse ONLY if empty or a short "Advertisement"/"Реклама" label
      const txt = (cur.textContent || "").trim();
      if (txt.length > 32 || (txt.length > 0 && !AD_LABEL_RE.test(txt))) break;
      const nextParent = cur.parentElement;
      hideElementHard(cur);
      cur = nextParent;
    }
  }

  function collapseBlockedUrls(urls) {
    if (!shieldActive || !Array.isArray(urls) || urls.length === 0 || !document.body) return;
    const urlSet = new Set(urls);
    const blockedHosts = new Set();
    for (const u of urls) {
      const h = extractHostSafe(u);
      if (h) blockedHosts.add(h);
    }
    const candidates = document.querySelectorAll("iframe[src], img[src], object[data], embed[src], a[href]");
    for (let i = 0; i < candidates.length; i++) {
      const el = candidates[i];
      if (el.dataset.quellCollapsed === "1") continue;
      const raw = el.getAttribute(el.tagName === "OBJECT" ? "data" : (el.tagName === "A" ? "href" : "src"));
      if (!raw) continue;
      let abs = raw;
      try { abs = new URL(raw, window.location.href).href; } catch (_) {}
      const matchExact = urlSet.has(abs) || urlSet.has(raw);
      const matchAdLink = el.tagName === "A" && blockedHosts.size > 0 && blockedHosts.has(extractHostSafe(abs));
      if (matchExact || matchAdLink) {
        hideElementHard(el);
        collapseEmptyAdWrappers(el);
      }
    }
  }

  // Neutralizes invisible full-viewport click-hijack overlays (position:fixed/absolute,
  // high z-index, covering >=60% viewport, transparent/empty with zero real UI controls).
  function sweepClickHijackOverlays() {
    if (!shieldActive || !isTopFrame || skipBehavioral || !document.body) return;
    const vw = window.innerWidth || 0;
    const vh = window.innerHeight || 0;
    if (vw < 100 || vh < 100) return;

    const children = document.body.children;
    const maxScan = Math.min(children.length, 60);
    for (let i = 0; i < maxScan; i++) {
      const el = children[i];
      if (!el || el.nodeType !== 1 || el.dataset.quellCollapsed === "1") continue;
      const tag = el.tagName;
      if (tag !== "DIV" && tag !== "A" && tag !== "IFRAME" && tag !== "SECTION" && tag !== "SPAN") continue;
      let cs;
      try { cs = getComputedStyle(el); } catch (_) { continue; }
      if (cs.display === "none" || cs.pointerEvents === "none") continue;
      if (cs.position !== "fixed" && cs.position !== "absolute") continue;
      const z = parseInt(cs.zIndex, 10);
      if (!Number.isFinite(z) || z < 900) continue;
      const r = el.getBoundingClientRect();
      if (r.width < vw * 0.6 || r.height < vh * 0.55) continue;

      // Never touch legitimate modals/drawers/video players containing text, inputs, or media
      if (el.querySelector("input, textarea, select, form, video, audio, dialog, [role='dialog']")) continue;
      const txt = (el.textContent || "").trim();
      if (txt.length > 0) continue;

      const opacity = parseFloat(cs.opacity);
      const bg = cs.backgroundColor || "";
      const isTransparent = (Number.isFinite(opacity) && opacity <= 0.08) ||
        bg === "transparent" ||
        bg === "rgba(0, 0, 0, 0)" ||
        bg === "rgba(255, 255, 255, 0)";
      const isAdAnchor = tag === "A" && hostMatchesSet(extractHostSafe(el.getAttribute("href") || ""), popupHostSet);
      if (isTransparent || isAdAnchor) {
        el.style.setProperty("pointer-events", "none", "important");
        hideElementHard(el);
      }
    }
  }

  const POPUNDER_ROTATOR_RE = /(\/splash\.php|\/popunder|\/afu\.php|\/in\/multitag|\/d\/d\.php|\/rtb\/|\/pop\.php|[?&](?:idzone|zoneid|zone_id|clickid|subid|banner_id|aff_id|partner_id)=)/i;

  // CSP-safe page-world `window.open` popunder defuser via Gecko Xray `exportFunction`.
  // Blocks scripted popups targeting ad/popunder/casino domains or disposable rotators while preserving OAuth/normal popups.
  function installWindowOpenGuard() {
    if (!shieldActive || !isTopFrame || skipBehavioral) return;
    if (typeof exportFunction !== "function" || !window.wrappedJSObject) return;
    try {
      const pageWin = window.wrappedJSObject;
      if (pageWin.__quellPopGuardInstalled) return;
      const origOpen = pageWin.open;
      if (typeof origOpen !== "function") return;
      const guardedOpen = exportFunction(function (url, target, features) {
        if (typeof url === "string" && url.trim().length > 0) {
          const targetHost = extractHostSafe(url);
          if (targetHost && targetHost !== pageHost &&
              (hostMatchesSet(targetHost, popupHostSet) || POPUNDER_ROTATOR_RE.test(url))) {
            return cloneInto(
              { closed: false, focus: () => {}, blur: () => {}, close: () => {}, location: { href: url } },
              pageWin,
              { cloneFunctions: true }
            );
          }
        }
        return origOpen.apply(this, arguments);
      }, pageWin);
      pageWin.open = guardedOpen;
      pageWin.__quellPopGuardInstalled = true;
    } catch (_) {}
  }

  let sweepTimer = null;
  function scheduleSweep() {
    if (sweepTimer !== null) return;
    sweepTimer = setTimeout(() => {
      sweepTimer = null;
      sweepClickHijackOverlays();
    }, 220);
  }

  function startOverlayObserver() {
    if (!isTopFrame || skipBehavioral || !document.body) return;
    sweepClickHijackOverlays();
    try {
      const obs = new MutationObserver(() => scheduleSweep());
      obs.observe(document.body, { childList: true });
    } catch (_) {}
  }

  browser.runtime.onMessage.addListener((msg) => {
    if (!msg || typeof msg !== "object") return undefined;
    if (msg.type === "collapse_elements" && Array.isArray(msg.urls)) {
      collapseBlockedUrls(msg.urls);
      return Promise.resolve({ ok: true });
    }
    return undefined;
  });

  browser.runtime
    .sendMessage({ type: "get_cosmetic", host: window.location.hostname })
    .then((res) => {
      if (!res) return;
      shieldActive = res.active === true;
      if (Array.isArray(res.popupHosts)) {
        popupHostSet = new Set(res.popupHosts);
      }
      if (res.css) {
        try {
          const style = document.createElement("style");
          style.setAttribute("data-quell-shield", "1");
          style.textContent = res.css;
          const target = document.head || document.documentElement;
          if (target) {
            target.appendChild(style);
          } else {
            document.addEventListener("DOMContentLoaded", () => {
              (document.head || document.documentElement)?.appendChild(style);
            }, { once: true });
          }
        } catch (e) {
          browser.runtime.sendMessage({ type: "debug", msg: `style err: ${e && e.message ? e.message : e}` }).catch(() => {});
        }
      }
      if (shieldActive && isTopFrame && !skipBehavioral) {
        installWindowOpenGuard();
        if (document.body) {
          startOverlayObserver();
        } else {
          document.addEventListener("DOMContentLoaded", startOverlayObserver, { once: true });
        }
      }
    })
    .catch(() => {});
})();
