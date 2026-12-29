(() => {
  "use strict";
  if (window.top !== window) return;

  const STYLE_EARLY_ID = "quell-dark-early";
  const STYLE_BASE_ID = "quell-dark-base";
  const STYLE_DYN_ID = "quell-dark-dyn";
  const ATTR_MODE = "data-quell-dark";

  const PRESETS = {
    standard: {
      bg: "#15171c",
      bgElev: "#1d2027",
      bgInput: "#22262f",
      fg: "#e4e6eb",
      fgMuted: "#a4aab8",
      border: "#2f3542",
      link: "#8ab4f8",
      linkVisited: "#c58af9",
      filter: "invert(0.91) hue-rotate(180deg) brightness(1.03) contrast(0.96)",
      bgLumTarget: 0.09
    },
    amoled: {
      bg: "#000000",
      bgElev: "#0d0e12",
      bgInput: "#16181f",
      fg: "#eceef2",
      fgMuted: "#9ea5b4",
      border: "#252935",
      link: "#8ab4f8",
      linkVisited: "#d0a2ff",
      filter: "invert(0.98) hue-rotate(180deg) brightness(1.02) contrast(1.02)",
      bgLumTarget: 0.02
    },
    warm: {
      bg: "#191612",
      bgElev: "#221e18",
      bgInput: "#2a251e",
      fg: "#e8dfd2",
      fgMuted: "#b3a796",
      border: "#3a3228",
      link: "#e0b36a",
      linkVisited: "#c99ee0",
      filter: "invert(0.90) hue-rotate(180deg) sepia(0.16) brightness(1.01) contrast(0.95)",
      bgLumTarget: 0.10
    }
  };

  let currentConfig = null;
  let receivedLiveUpdate = false;
  let lastAppliedSig = "";
  let nativeDarkSite = null; // Cached on clean pre-stamp probe; never confused by our own inline bg!
  let observer = null;
  let mutationTimer = null;
  const pendingNodes = new Set();
  let appliedActive = false;

  function activePreset() {
    return (currentConfig && PRESETS[currentConfig.preset]) || PRESETS.standard;
  }

  function normHost(h) {
    return (h || "").toLowerCase().replace(/^www\./, "").replace(/\.+$/, "");
  }

  function isExcluded(cfg) {
    if (!cfg || !cfg.enabled) return true;
    const host = normHost(location.hostname);
    if (!host || !Array.isArray(cfg.excluded)) return false;
    for (const ex of cfg.excluded) {
      const n = normHost(ex);
      if (n && (host === n || host.endsWith("." + n))) return true;
    }
    return false;
  }

  const NAMED_COLORS = {
    white: { r: 255, g: 255, b: 255, a: 1 },
    black: { r: 0, g: 0, b: 0, a: 1 },
    snow: { r: 255, g: 250, b: 250, a: 1 },
    ivory: { r: 255, g: 255, b: 240, a: 1 },
    whitesmoke: { r: 245, g: 245, b: 245, a: 1 },
    ghostwhite: { r: 248, g: 248, b: 255, a: 1 },
    aliceblue: { r: 240, g: 248, b: 255, a: 1 },
    lightgray: { r: 211, g: 211, b: 211, a: 1 },
    lightgrey: { r: 211, g: 211, b: 211, a: 1 },
    silver: { r: 192, g: 192, b: 192, a: 1 },
    gainsboro: { r: 220, g: 220, b: 220, a: 1 }
  };

  function parseColor(raw) {
    if (!raw || typeof raw !== "string") return null;
    const s = raw.trim().toLowerCase();
    if (!s || s === "transparent" || s === "none" || s === "inherit" || s === "initial" || s === "unset") return null;
    if (NAMED_COLORS[s]) return NAMED_COLORS[s];
    const mRgb = s.match(/^rgba?\(\s*([\d.]+)[,\s]+([\d.]+)[,\s]+([\d.]+)(?:\s*[,/]\s*([\d.]+%?))?\s*\)$/);
    if (mRgb) {
      let a = 1;
      if (mRgb[4] !== undefined) {
        a = mRgb[4].endsWith("%") ? parseFloat(mRgb[4]) / 100 : parseFloat(mRgb[4]);
      }
      if (a <= 0.03) return null;
      return { r: Math.min(255, +mRgb[1]), g: Math.min(255, +mRgb[2]), b: Math.min(255, +mRgb[3]), a };
    }
    const mHex = s.match(/^#([0-9a-f]{3,8})$/);
    if (mHex) {
      const h = mHex[1];
      if (h.length === 3 || h.length === 4) {
        const a = h.length === 4 ? parseInt(h[3] + h[3], 16) / 255 : 1;
        if (a <= 0.03) return null;
        return {
          r: parseInt(h[0] + h[0], 16),
          g: parseInt(h[1] + h[1], 16),
          b: parseInt(h[2] + h[2], 16),
          a
        };
      }
      if (h.length === 6 || h.length === 8) {
        const a = h.length === 8 ? parseInt(h.slice(6, 8), 16) / 255 : 1;
        if (a <= 0.03) return null;
        return {
          r: parseInt(h.slice(0, 2), 16),
          g: parseInt(h.slice(2, 4), 16),
          b: parseInt(h.slice(4, 6), 16),
          a
        };
      }
    }
    return null;
  }

  function luminance(c) {
    if (!c) return 1;
    const lin = v => {
      const n = v / 255;
      return n <= 0.03928 ? n / 12.92 : Math.pow((n + 0.055) / 1.055, 2.4);
    };
    return 0.2126 * lin(c.r) + 0.7152 * lin(c.g) + 0.0722 * lin(c.b);
  }

  function rgbToHsl(r, g, b) {
    r /= 255; g /= 255; b /= 255;
    const max = Math.max(r, g, b), min = Math.min(r, g, b);
    let h = 0, s = 0;
    const l = (max + min) / 2;
    if (max !== min) {
      const d = max - min;
      s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
      switch (max) {
        case r: h = (g - b) / d + (g < b ? 6 : 0); break;
        case g: h = (b - r) / d + 2; break;
        default: h = (r - g) / d + 4; break;
      }
      h /= 6;
    }
    return { h, s, l };
  }

  function hslToRgba(h, s, l, a) {
    const hue2rgb = (p, q, t) => {
      if (t < 0) t += 1;
      if (t > 1) t -= 1;
      if (t < 1 / 6) return p + (q - p) * 6 * t;
      if (t < 1 / 2) return q;
      if (t < 2 / 3) return p + (q - p) * (2 / 3 - t) * 6;
      return p;
    };
    let r, g, b;
    if (s === 0) {
      r = g = b = l;
    } else {
      const q = l < 0.5 ? l * (1 + s) : l + s - l * s;
      const p = 2 * l - q;
      r = hue2rgb(p, q, h + 1 / 3);
      g = hue2rgb(p, q, h);
      b = hue2rgb(p, q, h - 1 / 3);
    }
    const R = Math.round(r * 255), G = Math.round(g * 255), B = Math.round(b * 255);
    return a < 0.99 ? `rgba(${R},${G},${B},${a.toFixed(2)})` : `rgb(${R},${G},${B})`;
  }

  function mapBgColor(raw, preset) {
    const c = parseColor(raw);
    if (!c) return null;
    const { h, s, l } = rgbToHsl(c.r, c.g, c.b);
    if (l < 0.30) return null;
    if (s > 0.58 && l <= 0.56) return null;
    if (s > 0.30 && l > 0.65) {
      return hslToRgba(h, Math.min(0.42, s * 0.55), preset.bgLumTarget + 0.10, c.a);
    }
    const targetL = preset.bgLumTarget + (1 - l) * 0.16;
    const dampedS = s > 0.40 ? s * 0.55 : s * 0.75;
    return hslToRgba(h, dampedS, Math.min(0.22, Math.max(preset.bgLumTarget, targetL)), c.a);
  }

  function mapFgColor(raw) {
    const c = parseColor(raw);
    if (!c) return null;
    const { h, s, l } = rgbToHsl(c.r, c.g, c.b);
    if (l > 0.58) return null;
    if (s > 0.40) {
      const liftedL = Math.max(0.68, Math.min(0.80, 1.0 - l * 0.65));
      return hslToRgba(h, Math.min(0.88, s * 1.05), liftedL, c.a);
    }
    const targetL = 0.72 + (0.58 - l) * 0.34;
    return hslToRgba(h, s * 0.6, Math.min(0.92, targetL), c.a);
  }

  function mapBorderColor(raw) {
    const c = parseColor(raw);
    if (!c) return null;
    const { h, s, l } = rgbToHsl(c.r, c.g, c.b);
    if (l < 0.35) return null;
    return hslToRgba(h, s * 0.5, 0.22 + (1 - l) * 0.10, c.a);
  }

  // Probe site's TRUE native background color (strictly before any QDR inline stamping)
  function probeNativeDark() {
    const root = document.documentElement;
    if (!root) return false;

    const meta = document.querySelector('meta[name="color-scheme"]');
    if (meta) {
      const content = (meta.getAttribute("content") || "").toLowerCase().trim();
      if (content === "dark" || content === "only dark") return true;
    }

    // Check document.body and <html> first (true canvas background).
    for (const el of [document.body, root]) {
      if (!el || el.hasAttribute("data-qdr-bg")) continue;
      try {
        const cs = getComputedStyle(el);
        const bg = parseColor(cs.backgroundColor);
        if (bg && bg.a >= 0.6) {
          return luminance(bg) < 0.20;
        }
      } catch (_) {}
    }

    // If both body & html are transparent, only treat a root wrapper (main/#app/#root)
    // as native-dark when it actually spans most of the viewport AND uses light foreground text
    // (avoids false positives from a dark header/hero on a white page).
    const vw = window.innerWidth || 360;
    const vh = window.innerHeight || 640;
    const main = document.querySelector("main, #main, #app, #root, [role='main']");
    if (main && !main.hasAttribute("data-qdr-bg")) {
      try {
        const rect = main.getBoundingClientRect();
        if (rect.width >= vw * 0.6 && rect.height >= vh * 0.5) {
          const cs = getComputedStyle(main);
          const bg = parseColor(cs.backgroundColor);
          const fg = parseColor(cs.color);
          if (bg && bg.a >= 0.7 && luminance(bg) < 0.20 && (!fg || luminance(fg) > 0.40)) {
            return true;
          }
        }
      } catch (_) {}
    }
    return false;
  }

  function clearInlineOverrides() {
    for (const el of document.querySelectorAll("[data-qdr-bg]")) {
      el.style.removeProperty("background-color");
      el.removeAttribute("data-qdr-bg");
    }
    for (const el of document.querySelectorAll("[data-qdr-fg]")) {
      el.style.removeProperty("color");
      el.removeAttribute("data-qdr-fg");
    }
    for (const el of document.querySelectorAll("[data-qdr-bd]")) {
      el.style.removeProperty("border-color");
      el.removeAttribute("data-qdr-bd");
    }
    for (const el of document.querySelectorAll("[data-qdr-border]")) {
      el.style.removeProperty("border");
      el.removeAttribute("data-qdr-border");
    }
    for (const el of document.querySelectorAll("[data-qdr-logo]")) {
      el.style.removeProperty("filter");
      el.removeAttribute("data-qdr-logo");
    }
    for (const el of document.querySelectorAll("[data-qdr-bgimg]")) {
      el.style.removeProperty("background-image");
      el.removeAttribute("data-qdr-bgimg");
    }
  }

  function removeEarlyStyle() {
    const s0 = document.getElementById(STYLE_EARLY_ID);
    if (s0) s0.remove();
  }

  function removeStyles() {
    appliedActive = false;
    lastAppliedSig = "";
    if (observer) {
      observer.disconnect();
      observer = null;
    }
    if (mutationTimer) {
      clearTimeout(mutationTimer);
      mutationTimer = null;
    }
    pendingNodes.clear();
    removeEarlyStyle();
    const s1 = document.getElementById(STYLE_BASE_ID);
    if (s1) s1.remove();
    const s2 = document.getElementById(STYLE_DYN_ID);
    if (s2) s2.remove();
    if (document.documentElement) {
      document.documentElement.removeAttribute(ATTR_MODE);
      document.documentElement.setAttribute("data-qdr-ready", "1");
    }
    clearInlineOverrides();
  }

  function ensureStyleTag(id, css) {
    let el = document.getElementById(id);
    if (!el) {
      el = document.createElement("style");
      el.id = id;
      (document.head || document.documentElement).appendChild(el);
    }
    if (el.textContent !== css) el.textContent = css;
  }

  function buildFilterCss(preset) {
    return `
      html[${ATTR_MODE}="filter"] {
        color-scheme: dark !important;
        background-color: ${preset.bg} !important;
        filter: ${preset.filter} !important;
      }
      html[${ATTR_MODE}="filter"] img,
      html[${ATTR_MODE}="filter"] picture,
      html[${ATTR_MODE}="filter"] video,
      html[${ATTR_MODE}="filter"] canvas,
      html[${ATTR_MODE}="filter"] iframe,
      html[${ATTR_MODE}="filter"] embed,
      html[${ATTR_MODE}="filter"] object,
      html[${ATTR_MODE}="filter"] svg image,
      html[${ATTR_MODE}="filter"] [style*="background-image: url("],
      html[${ATTR_MODE}="filter"] [style*="background-image:url("] {
        filter: invert(1) hue-rotate(180deg) !important;
      }
      html[${ATTR_MODE}="filter"] picture img,
      html[${ATTR_MODE}="filter"] [style*="background-image: url("] img,
      html[${ATTR_MODE}="filter"] [style*="background-image:url("] img,
      html[${ATTR_MODE}="filter"] [style*="background-image: url("] video {
        filter: none !important;
      }
    `;
  }

  function buildDynamicBaseCss(preset) {
    return `
      html[${ATTR_MODE}="dynamic"] {
        color-scheme: dark !important;
        background-color: ${preset.bg} !important;
        color: ${preset.fg} !important;
      }
      html[${ATTR_MODE}="dynamic"] body {
        background-color: ${preset.bg} !important;
        color: ${preset.fg} !important;
      }
      html[${ATTR_MODE}="dynamic"] main,
      html[${ATTR_MODE}="dynamic"] article,
      html[${ATTR_MODE}="dynamic"] section,
      html[${ATTR_MODE}="dynamic"] header,
      html[${ATTR_MODE}="dynamic"] footer,
      html[${ATTR_MODE}="dynamic"] nav,
      html[${ATTR_MODE}="dynamic"] aside,
      html[${ATTR_MODE}="dynamic"] dialog,
      html[${ATTR_MODE}="dynamic"] table,
      html[${ATTR_MODE}="dynamic"] thead,
      html[${ATTR_MODE}="dynamic"] tbody,
      html[${ATTR_MODE}="dynamic"] tr,
      html[${ATTR_MODE}="dynamic"] td,
      html[${ATTR_MODE}="dynamic"] th {
        background-color: ${preset.bg};
        color: ${preset.fg};
        border-color: ${preset.border};
      }
      html[${ATTR_MODE}="dynamic"] pre,
      html[${ATTR_MODE}="dynamic"] code,
      html[${ATTR_MODE}="dynamic"] blockquote {
        background-color: ${preset.bgElev} !important;
        color: ${preset.fg} !important;
        border-color: ${preset.border} !important;
      }
      html[${ATTR_MODE}="dynamic"] input:not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="range"]),
      html[${ATTR_MODE}="dynamic"] textarea {
        color: ${preset.fg} !important;
        border-color: ${preset.border} !important;
      }
      html[${ATTR_MODE}="dynamic"] select,
      html[${ATTR_MODE}="dynamic"] .search-box {
        background-color: ${preset.bgInput} !important;
        color: ${preset.fg} !important;
        border-color: ${preset.border} !important;
      }
      html[${ATTR_MODE}="dynamic"] button,
      html[${ATTR_MODE}="dynamic"] [role="button"] {
        border-color: ${preset.border};
      }
      html[${ATTR_MODE}="dynamic"] input::placeholder,
      html[${ATTR_MODE}="dynamic"] textarea::placeholder {
        color: ${preset.fgMuted} !important;
        opacity: 1 !important;
      }
      html[${ATTR_MODE}="dynamic"] a {
        color: ${preset.link};
      }
      html[${ATTR_MODE}="dynamic"] a:visited {
        color: ${preset.linkVisited};
      }
      html[${ATTR_MODE}="dynamic"] hr {
        border-color: ${preset.border} !important;
      }
      html[${ATTR_MODE}="dynamic"] svg[fill="#000"],
      html[${ATTR_MODE}="dynamic"] svg[fill="#000000"],
      html[${ATTR_MODE}="dynamic"] svg[fill="black"],
      html[${ATTR_MODE}="dynamic"] svg path[fill="#000"],
      html[${ATTR_MODE}="dynamic"] svg path[fill="#000000"],
      html[${ATTR_MODE}="dynamic"] svg path[fill="black"] {
        fill: ${preset.fg} !important;
      }
      html[${ATTR_MODE}="dynamic"] img[src*="wordmark"],
      html[${ATTR_MODE}="dynamic"] .branding-box img[src$=".svg"],
      html[${ATTR_MODE}="dynamic"] header img[src*="wikipedia"][src$=".svg"] {
        filter: invert(1) hue-rotate(180deg) brightness(1.12) !important;
      }
    `;
  }

  const TEXT_VAR_RE = /(text|fg|ink|color-base|color-subtle|color-emphasized|label|heading|title|placeholder|icon|inverted|white)/i;
  const BG_VAR_RE = /(bg|background|surface|canvas|card|paper|sheet|panel|fill|input|field|box|container|header|footer|highlight|hover|active)/i;

  function buildDynamicOverrides(preset) {
    const out = [];
    const seen = new Set();
    const MAX_RULES = 3500;
    let count = 0;

    function visitRules(rules) {
      if (!rules || count >= MAX_RULES) return;
      for (let i = 0; i < rules.length && count < MAX_RULES; i++) {
        const rule = rules[i];
        if (rule.type === 1 && rule.selectorText && rule.style) {
          const st = rule.style;
          const decls = [];
          const bg = st.backgroundColor;
          if (bg) {
            const m = mapBgColor(bg, preset);
            if (m) decls.push(`background-color:${m}!important`);
          }
          const fg = st.color;
          if (fg) {
            const m = mapFgColor(fg);
            if (m) decls.push(`color:${m}!important`);
          }
          const bc = st.borderColor || st.borderTopColor || st.borderBottomColor || st.borderLeftColor || st.borderRightColor;
          if (bc) {
            const m = mapBorderColor(bc);
            if (m) decls.push(`border-color:${m}!important`);
          }
          for (let j = 0; j < st.length; j++) {
            const prop = st[j];
            if (!prop || !prop.startsWith("--")) continue;
            const val = st.getPropertyValue(prop).trim();
            const parsed = parseColor(val);
            if (!parsed) continue;
            const { l } = rgbToHsl(parsed.r, parsed.g, parsed.b);
            if (l >= 0.72 && !TEXT_VAR_RE.test(prop)) {
              const m = mapBgColor(val, preset);
              if (m) decls.push(`${prop}:${m}!important`);
            } else if (l <= 0.35 && (TEXT_VAR_RE.test(prop) || !BG_VAR_RE.test(prop))) {
              const m = mapFgColor(val);
              if (m) decls.push(`${prop}:${m}!important`);
            }
          }
          if (decls.length > 0) {
            const key = rule.selectorText + "|" + decls.join(";");
            if (!seen.has(key)) {
              seen.add(key);
              out.push(`${rule.selectorText}{${decls.join(";")}}`);
              count++;
            }
          }
        } else if (rule.cssRules) {
          if (rule.type === 4 && rule.media && rule.media.mediaText) {
            try {
              if (!window.matchMedia(rule.media.mediaText).matches) continue;
            } catch (_) {
              continue;
            }
          }
          visitRules(rule.cssRules);
        }
      }
    }

    for (let i = 0; i < document.styleSheets.length; i++) {
      const sheet = document.styleSheets[i];
      if (sheet.ownerNode && (sheet.ownerNode.id === STYLE_BASE_ID || sheet.ownerNode.id === STYLE_DYN_ID)) {
        continue;
      }
      try {
        visitRules(sheet.cssRules);
      } catch (_) {}
    }
    if (Array.isArray(document.adoptedStyleSheets)) {
      for (const sheet of document.adoptedStyleSheets) {
        try {
          visitRules(sheet.cssRules);
        } catch (_) {}
      }
    }
    return out.join("\n");
  }

  const SKIP_TAGS = new Set([
    "SCRIPT", "STYLE", "NOSCRIPT", "LINK", "META", "HEAD", "TITLE", "BR", "HR",
    "IMG", "PICTURE", "SOURCE", "VIDEO", "AUDIO", "CANVAS", "IFRAME", "SVG", "PATH", "G", "USE", "CIRCLE", "RECT"
  ]);

  function fixDarkMonochromeLogo(img) {
    if (!img || img.hasAttribute("data-qdr-logo")) return;
    const src = (img.currentSrc || img.getAttribute("src") || "").toLowerCase();
    if (!src || src.includes("googlelogo") || src.includes("photo") || src.includes("jpg") || src.includes("jpeg") || src.includes("webp")) {
      return;
    }
    const inHeader = Boolean(img.closest("header, nav, [role='banner'], .branding-box, [class*='header'], [class*='logo']"));
    if (!inHeader) return;
    if (src.includes("wordmark") || (src.includes(".svg") && (src.includes("wikipedia") || img.closest(".branding-box")))) {
      img.style.setProperty("filter", "invert(1) hue-rotate(180deg) brightness(1.12)", "important");
      img.setAttribute("data-qdr-logo", "1");
    }
  }

  function processElement(el, preset) {
    if (!el || el.nodeType !== 1) return;
    const tag = el.tagName;
    if (tag === "IMG") {
      fixDarkMonochromeLogo(el);
      return;
    }
    if (SKIP_TAGS.has(tag)) return;
    let cs;
    try {
      cs = getComputedStyle(el);
    } catch (_) {
      return;
    }

    const maskImg = cs.maskImage || cs.webkitMaskImage;
    if (maskImg && maskImg !== "none") {
      // CSS mask icon (e.g. Wikimedia minerva-icon / Codex / modern UI icons):
      // visible glyph comes from background-color, so brighten dark icon fills!
      if (!el.hasAttribute("data-qdr-bg")) {
        const mappedMask = mapFgColor(cs.backgroundColor);
        if (mappedMask) {
          el.style.setProperty("background-color", mappedMask, "important");
          el.setAttribute("data-qdr-bg", "1");
        }
      }
      return;
    }

    const bgImg = cs.backgroundImage;
    if (bgImg && bgImg.includes("data:image/svg+xml") && !el.hasAttribute("data-qdr-logo")) {
      const rect = el.getBoundingClientRect();
      if (rect.width > 0 && rect.width <= 48 && rect.height > 0 && rect.height <= 48) {
        el.style.setProperty("filter", "invert(0.88) hue-rotate(180deg) brightness(1.12)", "important");
        el.setAttribute("data-qdr-logo", "1");
      }
    }
    if (!bgImg || bgImg === "none" || bgImg.startsWith("linear-gradient")) {
      if (bgImg && bgImg.startsWith("linear-gradient") &&
          /(?:255,\s*255,\s*255|24[0-9],\s*24[0-9],\s*24[0-9]|25[0-5],\s*25[0-5],\s*25[0-5]|#fff|#f[0-9a-f]{2})/i.test(bgImg)) {
        el.style.setProperty("background-image", "none", "important");
        el.setAttribute("data-qdr-bgimg", "1");
      }
      if (!el.hasAttribute("data-qdr-bg")) {
        const isBorderlessInput = (tag === "INPUT" || tag === "TEXTAREA") &&
          cs.borderTopStyle === "none" && cs.borderBottomStyle === "none" &&
          cs.borderLeftStyle === "none" && cs.borderRightStyle === "none";
        if (isBorderlessInput) {
          el.style.setProperty("background-color", "transparent", "important");
          el.setAttribute("data-qdr-bg", "1");
        } else {
          const mappedBg = mapBgColor(cs.backgroundColor, preset);
          if (mappedBg) {
            const finalBg = (tag === "INPUT" || tag === "TEXTAREA") ? preset.bgInput
              : (tag === "BUTTON" || el.getAttribute("role") === "button") ? preset.bgElev
              : mappedBg;
            el.style.setProperty("background-color", finalBg, "important");
            el.setAttribute("data-qdr-bg", "1");
            if ((tag === "BUTTON" || el.getAttribute("role") === "button") && !el.hasAttribute("data-qdr-bd") && !el.hasAttribute("data-qdr-border")) {
              if (cs.borderTopStyle === "none" && cs.borderBottomStyle === "none") {
                el.style.setProperty("border", `1px solid ${preset.border}`, "important");
                el.setAttribute("data-qdr-border", "1");
              } else {
                el.style.setProperty("border-color", preset.border, "important");
                el.setAttribute("data-qdr-bd", "1");
              }
            }
          }
        }
      }
    }
    if (!el.hasAttribute("data-qdr-fg")) {
      const mappedFg = mapFgColor(cs.color);
      if (mappedFg) {
        el.style.setProperty("color", mappedFg, "important");
        el.setAttribute("data-qdr-fg", "1");
      }
    }
    if (!el.hasAttribute("data-qdr-bd") && (cs.borderTopWidth !== "0px" || cs.borderBottomWidth !== "0px")) {
      const mappedBd = mapBorderColor(cs.borderTopColor || cs.borderBottomColor);
      if (mappedBd) {
        el.style.setProperty("border-color", mappedBd, "important");
        el.setAttribute("data-qdr-bd", "1");
      }
    }
  }

  function processElementTree(rootNode, preset, maxElements) {
    if (!rootNode || (rootNode.nodeType !== 1 && rootNode.nodeType !== 11)) return;
    const walker = document.createTreeWalker(rootNode, NodeFilter.SHOW_ELEMENT);
    let visited = 0;
    const limit = maxElements || 6000;
    let node = rootNode.nodeType === 1 ? rootNode : walker.nextNode();
    while (node && visited < limit) {
      processElement(node, preset);
      if (node.shadowRoot) {
        processElementTree(node.shadowRoot, preset, Math.min(800, limit - visited));
      }
      visited++;
      node = walker.nextNode();
    }
  }

  function drainPendingNodes() {
    mutationTimer = null;
    if (!appliedActive || !currentConfig || currentConfig.engine === "filter") {
      pendingNodes.clear();
      return;
    }
    const preset = activePreset();
    let count = 0;
    for (const n of pendingNodes) {
      pendingNodes.delete(n);
      if (n.isConnected) processElementTree(n, preset, 500);
      count++;
      if (count >= 60) break;
    }
    if (pendingNodes.size > 0) {
      mutationTimer = setTimeout(drainPendingNodes, 120);
    }
  }

  function startObserver() {
    if (observer || !document.body) return;
    observer = new MutationObserver((muts) => {
      for (const m of muts) {
        if (m.type === "childList") {
          for (const n of m.addedNodes) {
            if (n.nodeType === 1) pendingNodes.add(n);
          }
        } else if (m.type === "attributes" && m.target && m.target.nodeType === 1) {
          pendingNodes.add(m.target);
        }
      }
      if (pendingNodes.size > 0 && !mutationTimer) {
        mutationTimer = setTimeout(drainPendingNodes, 150);
      }
    });
    observer.observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["class", "hidden"]
    });
  }

  function applyConfig(cfg, phase) {
    currentConfig = cfg;
    if (isExcluded(cfg)) {
      removeStyles();
      return;
    }
    const root = document.documentElement;
    if (!root) return;

    const preset = activePreset();
    // During document_start (before body exists), apply a minimal dark html backdrop
    // so light pages never flash harsh #FFFFFF during load; removed synchronously before
    // native-dark probing at DOMContentLoaded so natively dark sites never collide.
    if (phase === "early" || !document.body) {
      ensureStyleTag(
        STYLE_EARLY_ID,
        `html,body{background-color:${preset.bg}!important;color:${preset.fg}!important;color-scheme:dark!important;}` +
        `header,nav,main,div,section,button,a,input,select,textarea{background-color:${preset.bg}!important;color:${preset.fg}!important;border-color:${preset.border}!important;}`
      );
      return;
    }

    // Remove temporary early backdrop & release 0ms pre-paint CSS before probing genuine native-dark styles
    removeEarlyStyle();
    root.setAttribute("data-qdr-ready", "1");
    // Force synchronous style flush so getComputedStyle never reads stale pre-paint background
    void root.offsetHeight;

    // Probe native dark theme ONCE on a clean un-stamped DOM so window.load / preset switches
    // NEVER mistake our own inline dark background for a native dark site!
    if (nativeDarkSite === null) {
      const prevAttr = root.getAttribute(ATTR_MODE);
      if (prevAttr) root.removeAttribute(ATTR_MODE);
      nativeDarkSite = probeNativeDark();
      if (prevAttr) root.setAttribute(ATTR_MODE, prevAttr);
    }
    if (nativeDarkSite) {
      removeStyles();
      return;
    }

    const engine = cfg.engine === "filter" ? "filter" : "dynamic";
    const sig = engine + "|" + (cfg.preset || "standard");

    // If switching engine or preset live, strip stale inline colors first so new palette applies cleanly
    if (lastAppliedSig && lastAppliedSig !== sig) {
      clearInlineOverrides();
    }
    lastAppliedSig = sig;
    appliedActive = true;
    root.setAttribute(ATTR_MODE, engine);

    if (engine === "filter") {
      if (observer) { observer.disconnect(); observer = null; }
      const dyn = document.getElementById(STYLE_DYN_ID);
      if (dyn) dyn.remove();
      ensureStyleTag(STYLE_BASE_ID, buildFilterCss(preset));
    } else {
      ensureStyleTag(STYLE_BASE_ID, buildDynamicBaseCss(preset));
      const dynCss = buildDynamicOverrides(preset);
      if (dynCss) ensureStyleTag(STYLE_DYN_ID, dynCss);
      processElementTree(document.body, preset, 6000);
      startObserver();
    }
  }

  // Always register lifecycle hooks so enabling Dark Reader mid-load still applies cleanly
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", () => {
      if (currentConfig && currentConfig.enabled) applyConfig(currentConfig, "ready");
    }, { once: true });
  }
  window.addEventListener("load", () => {
    if (currentConfig && currentConfig.enabled) applyConfig(currentConfig, "load");
  }, { once: true });

  // Re-apply cleanly on SPA route changes (e.g. Chrome Web Store home -> detail -> search)
  let spaTimer = null;
  function scheduleSpaReapply() {
    if (!currentConfig || !currentConfig.enabled || spaTimer) return;
    spaTimer = setTimeout(() => {
      spaTimer = null;
      if (currentConfig && currentConfig.enabled && document.body) {
        applyConfig(currentConfig, "ready");
      }
    }, 320);
  }
  window.addEventListener("popstate", scheduleSpaReapply, { passive: true });
  window.addEventListener("hashchange", scheduleSpaReapply, { passive: true });

  browser.runtime.onMessage.addListener((msg) => {
    if (msg && msg.type === "quell_dark_update" && msg.config) {
      receivedLiveUpdate = true;
      applyConfig(msg.config, document.readyState === "loading" ? "early" : "ready");
    }
  });

  function releasePrepaint() {
    if (document.documentElement) document.documentElement.setAttribute("data-qdr-ready", "1");
  }

  browser.runtime.sendMessage({ type: "get_dark_config" }).then((cfg) => {
    if (receivedLiveUpdate) return;
    if (!cfg || !cfg.enabled) {
      currentConfig = cfg || null;
      releasePrepaint();
      return;
    }
    currentConfig = cfg;
    applyConfig(cfg, document.readyState === "loading" ? "early" : "ready");
  }).catch(() => {
    releasePrepaint();
  });
})();
