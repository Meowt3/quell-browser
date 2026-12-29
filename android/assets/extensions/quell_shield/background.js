"use strict";

let enabled = true;
let domains = new Set();
let thirdPartyDomains = new Set();
let popupDomains = new Set();
let allowDomains = new Set();
let whitelist = new Set();
let privateWhitelist = new Set();
let urlPatterns = [];
let urlPatternsRegex = null;
let hostPathIndex = new Map();
let regDomainCache = new Map();
let lastPageUrl = "";
let lastPageHost = "";
let lastNormPageHost = "";
let cosmeticCss = "";
let domainCosmetic = new Map();
let configLoaded = false;
let configWaiters = [];

let pendingBlocked = 0;
let flushTimer = null;
let darkConfig = { enabled: false, engine: "dynamic", preset: "standard", excluded: [] };
let darkConfigReady = false;
let darkConfigWaiters = [];

const DARK_BG_BY_PRESET = { standard: "#15171c", amoled: "#000000", warm: "#191612" };
let darkPrepaintHandle = null;
let darkPrepaintSig = "";
let darkPrepaintSeq = 0;

function syncDarkPrepaintCss(cfg) {
  if (!browser.contentScripts || !browser.contentScripts.register) return;
  const enabled = Boolean(cfg && cfg.enabled);
  const bg = DARK_BG_BY_PRESET[(cfg && cfg.preset) || "standard"] || "#15171c";
  const excluded = Array.isArray(cfg && cfg.excluded) ? cfg.excluded : [];
  const sig = enabled ? `${bg}|${excluded.join(",")}` : "off";
  if (sig === darkPrepaintSig) return;
  darkPrepaintSig = sig;
  const seq = ++darkPrepaintSeq;
  const prev = darkPrepaintHandle;
  darkPrepaintHandle = null;
  if (prev) prev.unregister().catch(() => {});
  if (!enabled) return;
  const excludeMatches = [
    "*://accounts.firefox.com/*",
    "*://oauth.accounts.firefox.com/*",
    "*://addons.mozilla.org/*"
  ];
  const DOMAIN_RE = /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*$/;
  const IPV4_RE = /^\d{1,3}(?:\.\d{1,3}){3}$/;
  for (const h of excluded) {
    const clean = String(h || "").trim().toLowerCase().replace(/^www\./, "").replace(/\.+$/, "");
    if (!clean || !DOMAIN_RE.test(clean)) continue;
    excludeMatches.push(`*://${clean}/*`);
    if (!IPV4_RE.test(clean)) {
      excludeMatches.push(`*://*.${clean}/*`);
    }
  }
  const code = `html:not([data-qdr-ready]){background-color:${bg}!important;color-scheme:dark!important;}` +
    `html:not([data-qdr-ready]) body{background-color:${bg}!important;}`;
  browser.contentScripts.register({
    matches: ["http://*/*", "https://*/*"],
    excludeMatches,
    allFrames: false,
    runAt: "document_start",
    css: [{ code }]
  }).then(handle => {
    if (seq !== darkPrepaintSeq) {
      handle.unregister().catch(() => {});
    } else {
      darkPrepaintHandle = handle;
    }
  }).catch(() => {
    if (seq === darkPrepaintSeq) darkPrepaintSig = "";
  });
}

try {
  if (browser.storage && browser.storage.local) {
    browser.storage.local.get("quell_dark_config").then(res => {
      if (!darkConfigReady && res && res.quell_dark_config && typeof res.quell_dark_config === "object") {
        darkConfig = res.quell_dark_config;
        darkConfigReady = true;
        syncDarkPrepaintCss(darkConfig);
        const w = darkConfigWaiters;
        darkConfigWaiters = [];
        for (const fn of w) fn(darkConfig);
      }
    }).catch(() => {});
  }
} catch (_) {}

function waitForDarkConfig() {
  if (darkConfigReady) return Promise.resolve(darkConfig);
  return new Promise(resolve => {
    const onReady = (cfg) => {
      clearTimeout(timer);
      resolve(cfg);
    };
    const timer = setTimeout(() => {
      const idx = darkConfigWaiters.indexOf(onReady);
      if (idx !== -1) darkConfigWaiters.splice(idx, 1);
      resolve(darkConfig);
    }, 2500);
    darkConfigWaiters.push(onReady);
  });
}
let nativePort = null;
let reconnectTimer = null;
let reconnectDelayMs = 500;
let activeStoreTabId = null;
const storeTabs = new Map();
const lastReadyAt = new Map();
const recentUserByTab = new Map();

function forgetStoreTab(tabId) {
  storeTabs.delete(tabId);
  lastReadyAt.delete(tabId);
  if (activeStoreTabId === tabId) activeStoreTabId = null;
}

function isAllowedStoreSender(sender) {
  if (!sender || sender.id !== browser.runtime.id || sender.frameId !== 0) return false;
  if (!sender.tab || !Number.isInteger(sender.tab.id) || typeof sender.tab.incognito !== "boolean") return false;
  try {
    const u = new URL(sender.url || "");
    if (u.protocol !== "https:" || u.port || u.username || u.password) return false;
    const h = u.hostname.toLowerCase();
    return h === "addons.mozilla.org" || h === "chromewebstore.google.com";
  } catch (_) {
    return false;
  }
}

function strictOrigin(urlStr) {
  try {
    const u = new URL(urlStr || "");
    if ((u.protocol !== "https:" && u.protocol !== "http:") || u.username || u.password) return null;
    return u.origin && u.origin !== "null" ? u.origin : null;
  } catch (_) {
    return null;
  }
}

function effectiveStoreUrl(sender, msgHref) {
  const base = sender.url || "";
  if (typeof msgHref !== "string" || !msgHref || msgHref.length > 8192) return base;
  try {
    const s = new URL(base);
    const m = new URL(msgHref);
    const normalized = m.origin + m.pathname;
    if (
      m.protocol === "https:" &&
      !m.port &&
      !m.username &&
      !m.password &&
      m.origin === s.origin &&
      normalized.length <= 8192
    ) {
      return normalized;
    }
  } catch (_) {}
  return base;
}

function broadcastStoreState(state) {
  if (!browser.tabs || !browser.tabs.sendMessage || !state || typeof state.isPrivate !== "boolean") return;
  if (activeStoreTabId === null) return;
  const tabId = activeStoreTabId;
  const incognito = storeTabs.get(tabId);
  if (incognito !== state.isPrivate) return;
  browser.tabs.sendMessage(tabId, { type: "store_state", state }).catch(() => {
    forgetStoreTab(tabId);
  });
}

function scanLoginTab(tabId) {
  browser.tabs.sendMessage(tabId, {type:"autofill_scan"}, {frameId:0}).catch(() => {});
}

function scanActiveLogins() {
  browser.tabs.query({active:true}).then(tabs => {
    for (const t of tabs) if (Number.isInteger(t.id) && t.active) scanLoginTab(t.id);
  }).catch(() => {});
}

if (browser.tabs && browser.tabs.onActivated) {
  browser.tabs.onActivated.addListener((activeInfo) => {
    if (Number.isInteger(activeInfo?.tabId)) scanLoginTab(activeInfo.tabId);
    if (activeInfo && Number.isInteger(activeInfo.tabId) && storeTabs.has(activeInfo.tabId)) {
      activeStoreTabId = activeInfo.tabId;
      lastReadyAt.delete(activeInfo.tabId);
    } else {
      activeStoreTabId = null;
    }
  });
}

if (browser.tabs && browser.tabs.onRemoved) {
  browser.tabs.onRemoved.addListener((tabId) => {
    forgetStoreTab(tabId);
    recentUserByTab.delete(tabId);
  });
}

if (browser.tabs && browser.tabs.onUpdated) {
  browser.tabs.onUpdated.addListener((tabId, changeInfo) => {
    if (changeInfo && changeInfo.status === "loading" && changeInfo.url) {
      const remembered = recentUserByTab.get(tabId);
      if (remembered) {
        const nextOrigin = strictOrigin(changeInfo.url);
        if (!nextOrigin || nextOrigin !== remembered.origin) {
          recentUserByTab.delete(tabId);
        }
      }
      try {
        const u = new URL(changeInfo.url);
        const h = u.hostname.toLowerCase();
        if (u.protocol !== "https:" || u.port || u.username || u.password ||
            (h !== "addons.mozilla.org" && h !== "chromewebstore.google.com")) {
          forgetStoreTab(tabId);
        }
      } catch (_) {
        forgetStoreTab(tabId);
      }
    }
  });
}

function sendDebug(msg) {
  if (!nativePort) return;
  try {
    nativePort.postMessage({ type: "debug", msg: String(msg) });
  } catch (_) {}
}

function normalizeHost(raw) {
  if (!raw) return "";
  return raw.toLowerCase().replace(/\.+$/, "").replace(/^www\./, "");
}

function hostMatchesSet(host, set) {
  let cur = host.replace(/\.+$/, "");
  while (cur) {
    if (set.has(cur)) return true;
    const dot = cur.indexOf(".");
    if (dot === -1) return false;
    cur = cur.slice(dot + 1);
  }
  return false;
}

function hostMatchesSuffix(host, ruleHost) {
  const h = host.replace(/\.+$/, "");
  return h === ruleHost || h.endsWith("." + ruleHost);
}

function isIpLiteral(host) {
  return host.includes(":") || /^\d{1,3}(\.\d{1,3}){3}$/.test(host);
}

const TWO_LEVEL_TLDS = new Set([
  "jp:or", "jp:ne", "jp:go", "jp:ad", "jp:gr",
  "ua:in", "ua:kiev", "ua:dn", "ua:kh", "ua:od", "ua:lviv",
  "ru:msk", "ru:spb", "uk:me", "uk:ltd", "uk:plc"
]);

function registrableDomain(host) {
  const clean = host.replace(/\.+$/, "");
  const cached = regDomainCache.get(clean);
  if (cached !== undefined) return cached;
  let result = clean;
  if (!isIpLiteral(clean)) {
    const parts = clean.split(".");
    if (parts.length > 2) {
      const last1 = parts[parts.length - 1];
      const last2 = parts[parts.length - 2];
      const isTwoLevel =
        last1.length === 2 &&
        (last2 === "co" || last2 === "com" || last2 === "org" || last2 === "net" ||
          last2 === "gov" || last2 === "ac" || last2 === "edu" || last2 === "mil" ||
          TWO_LEVEL_TLDS.has(last1 + ":" + last2));
      result = parts.slice(parts.length - (isTwoLevel ? 3 : 2)).join(".");
    }
  }
  if (regDomainCache.size > 512) regDomainCache.clear();
  regDomainCache.set(clean, result);
  return result;
}

function escapeRegExpLiteral(str) {
  return str.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

// Zero-allocation ASCII HTTP(S) host/path parser for the webRequest hot path.
// Falls back to `new URL()` only for credentials (`@`), non-ASCII/punycode, or unusual schemes.
function fastParseHttpUrl(urlStr) {
  if (!urlStr || typeof urlStr !== "string") return null;
  let schemeEnd = -1;
  if (urlStr.startsWith("https://")) schemeEnd = 8;
  else if (urlStr.startsWith("http://")) schemeEnd = 7;
  else {
    try {
      const u = new URL(urlStr);
      return {
        host: u.hostname.toLowerCase().replace(/\.+$/, ""),
        pathname: u.pathname,
        pathAndQuery: u.pathname + u.search
      };
    } catch (_) {
      return null;
    }
  }
  const len = urlStr.length;
  let slash = urlStr.indexOf("/", schemeEnd);
  let q = urlStr.indexOf("?", schemeEnd);
  let hash = urlStr.indexOf("#", schemeEnd);
  let authEnd = len;
  if (slash !== -1 && slash < authEnd) authEnd = slash;
  if (q !== -1 && q < authEnd) authEnd = q;
  if (hash !== -1 && hash < authEnd) authEnd = hash;
  const authority = urlStr.slice(schemeEnd, authEnd);
  if (!authority) return null;
  // Fall back to standard URL parser for userinfo (`@`) or non-ASCII hostnames
  if (authority.indexOf("@") !== -1) {
    try {
      const u = new URL(urlStr);
      return {
        host: u.hostname.toLowerCase().replace(/\.+$/, ""),
        pathname: u.pathname,
        pathAndQuery: u.pathname + u.search
      };
    } catch (_) {
      return null;
    }
  }
  for (let i = 0; i < authority.length; i++) {
    if (authority.charCodeAt(i) > 127) {
      try {
        const u = new URL(urlStr);
        return {
          host: u.hostname.toLowerCase().replace(/\.+$/, ""),
          pathname: u.pathname,
          pathAndQuery: u.pathname + u.search
        };
      } catch (_) {
        return null;
      }
    }
  }
  let host = authority;
  if (host.charCodeAt(0) === 91) { // '[' IPv6 literal
    const closeBracket = host.indexOf("]");
    if (closeBracket === -1) return null;
    host = host.slice(0, closeBracket + 1);
  } else {
    const colon = host.indexOf(":");
    if (colon !== -1) host = host.slice(0, colon);
  }
  host = host.toLowerCase();
  while (host.endsWith(".")) host = host.slice(0, -1);
  if (!host) return null;

  let pathEnd = len;
  if (hash !== -1 && hash < pathEnd) pathEnd = hash;
  const pathStart = slash !== -1 && slash < pathEnd ? slash : -1;
  const queryStart = q !== -1 && q < pathEnd ? q : -1;
  const pathname = pathStart !== -1
    ? urlStr.slice(pathStart, queryStart !== -1 ? queryStart : pathEnd)
    : "/";
  const pathAndQuery = pathStart !== -1
    ? urlStr.slice(pathStart, pathEnd)
    : (queryStart !== -1 ? "/" + urlStr.slice(queryStart, pathEnd) : "/");
  return { host, pathname, pathAndQuery };
}

function extractHost(urlStr) {
  if (!urlStr) return "";
  const parsed = fastParseHttpUrl(urlStr);
  return parsed ? parsed.host : "";
}

function hostHasPathBucket(host) {
  if (hostPathIndex.size === 0) return null;
  let cur = host;
  while (cur) {
    const rules = hostPathIndex.get(cur);
    if (rules) return rules;
    const dot = cur.indexOf(".");
    if (dot === -1) break;
    cur = cur.slice(dot + 1);
  }
  return null;
}

function applyConfig(cfg) {
  try {
    if (!cfg || typeof cfg !== "object") return;
    enabled = Boolean(cfg.enabled);
    domains = new Set(Array.isArray(cfg.domains) ? cfg.domains : []);
    thirdPartyDomains = new Set(Array.isArray(cfg.third_party_domains) ? cfg.third_party_domains : []);
    popupDomains = new Set(Array.isArray(cfg.popup_domains) ? cfg.popup_domains : []);
    allowDomains = new Set(Array.isArray(cfg.allow_domains) ? cfg.allow_domains : []);
    whitelist = new Set(Array.isArray(cfg.whitelist) ? cfg.whitelist.map(normalizeHost) : []);
    privateWhitelist = new Set(Array.isArray(cfg.private_whitelist) ? cfg.private_whitelist.map(normalizeHost) : []);
    urlPatterns = Array.isArray(cfg.url_patterns)
      ? cfg.url_patterns.filter(p => typeof p === "string" && p.length > 0)
      : [];
    urlPatternsRegex = urlPatterns.length > 0
      ? new RegExp(urlPatterns.map(escapeRegExpLiteral).join("|"), "i")
      : null;
    hostPathIndex = new Map();
    if (Array.isArray(cfg.host_path_rules)) {
      for (const raw of cfg.host_path_rules) {
        if (typeof raw !== "string") continue;
        const tpOnly = raw.startsWith("tp|");
        const body = tpOnly ? raw.slice(3) : raw;
        const slash = body.indexOf("/");
        if (slash > 0) {
          const host = body.slice(0, slash).toLowerCase();
          const path = body.slice(slash).toLowerCase();
          let bucket = hostPathIndex.get(host);
          if (!bucket) {
            bucket = [];
            hostPathIndex.set(host, bucket);
          }
          bucket.push({ path, tpOnly });
        }
      }
    }
    regDomainCache.clear();
    lastPageUrl = "";
    lastPageHost = "";
    lastNormPageHost = "";
    cosmeticCss = typeof cfg.cosmetic_css === "string" ? cfg.cosmetic_css : "";
    domainCosmetic = new Map();
    if (cfg.domain_cosmetic && typeof cfg.domain_cosmetic === "object" && !Array.isArray(cfg.domain_cosmetic)) {
      for (const [host, css] of Object.entries(cfg.domain_cosmetic)) {
        if (host && typeof css === "string" && css.length > 0) {
          domainCosmetic.set(normalizeHost(host), css);
        }
      }
    }
    configLoaded = true;
    if (configWaiters.length > 0) {
      const pending = configWaiters;
      configWaiters = [];
      for (const resolve of pending) resolve();
    }
    sendDebug(
      `cfg ok en=${enabled} dom=${domains.size} tp=${thirdPartyDomains.size} pop=${popupDomains.size} pat=${urlPatterns.length} dcos=${domainCosmetic.size}`
    );
  } catch (e) {
    sendDebug(`cfg err: ${e && e.message ? e.message : e}`);
  }
}

function flushBlocked() {
  flushTimer = null;
  if (pendingBlocked <= 0 || !nativePort) {
    return;
  }
  const count = pendingBlocked;
  try {
    nativePort.postMessage({ type: "blocked", count });
    pendingBlocked = 0;
  } catch (_) {}
}

function reportBlocked() {
  pendingBlocked += 1;
  if (!flushTimer) {
    flushTimer = setTimeout(flushBlocked, 400);
  }
}

function shouldBlockRequest(details) {
  if (!enabled) return false;
  if (details.type === "main_frame") return false;
  const parsedUrl = fastParseHttpUrl(details.url);
  if (!parsedUrl) return false;
  const reqHost = parsedUrl.host;

  // Candidate-first fast exit: ~95% of clean subresources match ZERO block rules
  // and return immediately without parsing pageUrl, frameAncestors, or whitelists.
  const hitDomain = domains.size > 0 && hostMatchesSet(reqHost, domains);
  const hitThirdParty = !hitDomain && thirdPartyDomains.size > 0 && hostMatchesSet(reqHost, thirdPartyDomains);
  const pathBucket = (!hitDomain && !hitThirdParty) ? hostHasPathBucket(reqHost) : null;
  let hitPattern = false;
  if (!hitDomain && !hitThirdParty && !pathBucket) {
    if (!urlPatternsRegex) return false;
    hitPattern = urlPatternsRegex.test(parsedUrl.pathname.toLowerCase());
    if (!hitPattern) return false;
  }

  // Only candidate matches pay for page/frame/whitelist/allowlist resolution
  if (allowDomains.size > 0 && hostMatchesSet(reqHost, allowDomains)) {
    return false;
  }

  const pageUrl = details.documentUrl || details.originUrl || details.initiator || "";
  let pageHost = "";
  let normPageHost = "";
  if (pageUrl) {
    if (pageUrl === lastPageUrl) {
      pageHost = lastPageHost;
      normPageHost = lastNormPageHost;
    } else {
      pageHost = extractHost(pageUrl);
      normPageHost = normalizeHost(pageHost);
      lastPageUrl = pageUrl;
      lastPageHost = pageHost;
      lastNormPageHost = normPageHost;
    }
  }
  let topFrameHost = "";
  let normTopHost = "";
  if (Array.isArray(details.frameAncestors) && details.frameAncestors.length > 0) {
    const topFrame = details.frameAncestors[details.frameAncestors.length - 1];
    topFrameHost = extractHost(topFrame && topFrame.url ? topFrame.url : "");
    normTopHost = normalizeHost(topFrameHost);
  }
  if (normPageHost === "accounts.firefox.com" || normPageHost === "oauth.accounts.firefox.com" ||
      normPageHost === "accounts.google.com" || normTopHost === "accounts.google.com") {
    return false;
  }
  const isIncognito = details.incognito === true;
  const activeWl = isIncognito ? privateWhitelist : whitelist;
  if (activeWl.size > 0) {
    if (normPageHost && hostMatchesSet(normPageHost, activeWl)) return false;
    if (normTopHost && hostMatchesSet(normTopHost, activeWl)) return false;
  }

  if (hitDomain) return true;

  const partyHost = topFrameHost || pageHost;
  const isThirdParty = Boolean(partyHost && registrableDomain(reqHost) !== registrableDomain(partyHost));
  if (hitThirdParty) return isThirdParty;

  if (pathBucket) {
    const pathAndQuery = parsedUrl.pathAndQuery.toLowerCase();
    let curHost = reqHost;
    while (curHost) {
      const rules = hostPathIndex.get(curHost);
      if (rules) {
        for (let i = 0; i < rules.length; i++) {
          const rule = rules[i];
          if (rule.tpOnly && !isThirdParty) continue;
          if (pathAndQuery.startsWith(rule.path)) return true;
        }
      }
      const dot = curHost.indexOf(".");
      if (dot === -1) break;
      curHost = curHost.slice(dot + 1);
    }
  }
  if (hitPattern || (urlPatternsRegex && urlPatternsRegex.test(parsedUrl.pathname.toLowerCase()))) {
    return true;
  }
  return false;
}

const pendingCollapseByTab = new Map();

function queueElementCollapse(tabId, url, resType) {
  if (!Number.isInteger(tabId) || tabId < 0 || !url) return;
  if (resType !== "sub_frame" && resType !== "image" && resType !== "imageset" && resType !== "object") return;
  let entry = pendingCollapseByTab.get(tabId);
  if (!entry) {
    entry = { urls: new Set(), timer: null };
    pendingCollapseByTab.set(tabId, entry);
  }
  if (entry.urls.size < 40) entry.urls.add(url);
  if (!entry.timer) {
    entry.timer = setTimeout(() => {
      pendingCollapseByTab.delete(tabId);
      if (browser.tabs && browser.tabs.sendMessage) {
        browser.tabs.sendMessage(tabId, {
          type: "collapse_elements",
          urls: Array.from(entry.urls)
        }).catch(() => {});
      }
    }, 45);
  }
}

browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    try {
      if (shouldBlockRequest(details)) {
        // Never persist private-browsing block counts to disk
        if (details.incognito === false) {
          reportBlocked();
        }
        queueElementCollapse(details.tabId, details.url, details.type);
        return { cancel: true };
      }
    } catch (e) {
      if (details && details.incognito === false) {
        sendDebug(`req err: ${e && e.message ? e.message : e}`);
      }
    }
    return {};
  },
  {
    urls: ["http://*/*", "https://*/*"],
    types: ["script", "stylesheet", "xmlhttprequest", "image", "imageset", "sub_frame", "beacon", "ping", "object", "media", "websocket", "csp_report", "other"]
  },
  ["blocking"]
);

// Strip HTTP Refresh header redirects targeting blocked ad/popup domains
if (browser.webRequest && browser.webRequest.onHeadersReceived) {
  browser.webRequest.onHeadersReceived.addListener(
    (details) => {
      if (!enabled || !Array.isArray(details.responseHeaders)) return {};
      let modified = false;
      const out = [];
      for (const h of details.responseHeaders) {
        if (h && typeof h.name === "string" && h.name.toLowerCase() === "refresh" && typeof h.value === "string") {
          const m = /url\s*=\s*['"]?([^'";\s]+)/i.exec(h.value);
          if (m && m[1]) {
            const parsed = fastParseHttpUrl(m[1]);
            if (parsed && (hostMatchesSet(parsed.host, popupDomains) || hostMatchesSet(parsed.host, domains))) {
              modified = true;
              if (details.incognito === false) reportBlocked();
              continue;
            }
          }
        }
        out.push(h);
      }
      return modified ? { responseHeaders: out } : {};
    },
    { urls: ["http://*/*", "https://*/*"], types: ["main_frame", "sub_frame"] },
    ["blocking", "responseHeaders"]
  );
}

function waitForConfig() {
  if (configLoaded) return Promise.resolve();
  return new Promise((resolve) => {
    let done = false;
    let timer = null;
    const finish = () => {
      if (done) return;
      done = true;
      if (timer !== null) {
        clearTimeout(timer);
        timer = null;
      }
      const idx = configWaiters.indexOf(finish);
      if (idx !== -1) configWaiters.splice(idx, 1);
      resolve();
    };
    configWaiters.push(finish);
    timer = setTimeout(finish, 1500);
  });
}

function buildCosmeticResponse(rawHost, isIncognito) {
  const host = normalizeHost(rawHost || "");
  if (!enabled || (host && hostMatchesSet(host, isIncognito ? privateWhitelist : whitelist))) {
    return { css: "", active: false, popupHosts: [] };
  }
  let css = cosmeticCss;
  let cur = host;
  while (cur) {
    const extra = domainCosmetic.get(cur);
    if (extra) css += extra;
    const dot = cur.indexOf(".");
    if (dot === -1) break;
    cur = cur.slice(dot + 1);
  }
  return {
    css,
    active: true,
    popupHosts: Array.from(popupDomains)
  };
}

let pendingTranslateReqs = new Map();
let nextTranslateReqId = 1;

browser.runtime.onMessage.addListener((msg, sender) => {
  if (!msg || !sender || sender.id !== browser.runtime.id) return undefined;
  if (msg.type === "translate_batch" && Array.isArray(msg.segments) && typeof msg.targetLang === "string") {
    if (!nativePort || sender.frameId !== 0 || !sender.tab) {
      return Promise.resolve({ translations: [] });
    }
    const reqId = String(nextTranslateReqId++);
    return new Promise((resolve) => {
      const timer = setTimeout(() => {
        pendingTranslateReqs.delete(reqId);
        resolve({ translations: [] });
      }, 25000);
      pendingTranslateReqs.set(reqId, (payload) => {
        clearTimeout(timer);
        resolve(payload || { translations: [] });
      });
      try {
        nativePort.postMessage({
          type: "translate_batch",
          reqId,
          targetLang: msg.targetLang,
          isPrivate: sender.tab.incognito === true,
          segments: msg.segments
        });
      } catch (_) {
        clearTimeout(timer);
        pendingTranslateReqs.delete(reqId);
        resolve({ translations: [] });
      }
    });
  }
  if (msg.type === "script_call") return handleScriptCall(msg, sender);
  if (msg.type === "debug" && msg.msg) {
    if (sender.tab && sender.tab.incognito === false) sendDebug(`cs: ${String(msg.msg).slice(0, 240)}`);
    return undefined;
  }
  if (msg.type === "store_page_ready" || msg.type === "store_button_status" || msg.type === "store_install_click") {
    if (!isAllowedStoreSender(sender)) {
      if (sender.tab && sender.tab.incognito === false) {
        sendDebug(`store reject type=${msg.type} frame=${sender.frameId}`);
      }
      return undefined;
    }
    const tabId = sender.tab.id;
    const isIncog = sender.tab.incognito;
    const isActive = sender.tab.active === true;
    const prevActiveTabId = activeStoreTabId;
    storeTabs.set(tabId, isIncog);
    if (isActive) {
      activeStoreTabId = tabId;
    }
    if (!isActive) {
      return msg.type === "store_page_ready" ? Promise.resolve({ state: null, dropped: true }) : undefined;
    }
    if (nativePort) {
      try {
        const pageUrl = effectiveStoreUrl(sender, msg.href);
        if (msg.type === "store_page_ready") {
          const now = Date.now();
          const prev = lastReadyAt.get(tabId);
          if (!prev || prevActiveTabId !== tabId || prev.url !== pageUrl || now - prev.at >= 200) {
            lastReadyAt.set(tabId, { url: pageUrl, at: now });
            nativePort.postMessage({ type: "store_page_ready", isPrivate: isIncog, url: pageUrl });
          }
        } else if (msg.type === "store_button_status") {
          nativePort.postMessage({ type: "store_button_status", replaced: Boolean(msg.replaced), isPrivate: isIncog, url: pageUrl });
        } else if (msg.type === "store_install_click") {
          if (msg.action === "install" || msg.action === "remove") {
            if (!isIncog) {
              sendDebug(`store click act=${msg.action} active=true`);
            }
            nativePort.postMessage({ type: "store_install_click", action: msg.action, isPrivate: isIncog, url: pageUrl });
          }
        }
      } catch (_) {}
    }
    if (msg.type === "store_page_ready") {
      return Promise.resolve({ state: null });
    }
    return undefined;
  }
  if (msg.type === "autofill_form_detected") {
    if (
      sender.frameId !== 0 ||
      !sender.tab ||
      !Number.isInteger(sender.tab.id) ||
      typeof sender.tab.incognito !== "boolean" ||
      sender.tab.active !== true
    ) {
      return undefined;
    }
    const senderOrigin = strictOrigin(sender.url || "");
    if (!senderOrigin) return undefined;
    const msgOrigin = typeof msg.origin === "string" ? msg.origin : "";
    if (msgOrigin !== senderOrigin || !/^[a-f0-9]{32}$/.test(msg.docKey) ||
        !["username","password","none","cancel","advance","enter"].includes(msg.stage)) return undefined;
    if (nativePort) {
      try {
        nativePort.postMessage({
          type: "autofill_form_detected",
          origin: senderOrigin,
          webTab: sender.tab.id,
          docKey: msg.docKey,
          stage: msg.stage,
          focused: msg.focused === true,
          isPrivate: sender.tab.incognito
        });
      } catch (_) {}
    }
    return undefined;
  }
  if (msg.type === "autofill_remember_user") {
    if (
      sender.frameId !== 0 ||
      !sender.tab ||
      !Number.isInteger(sender.tab.id) ||
      sender.tab.incognito !== false ||
      sender.tab.active !== true
    ) {
      return undefined;
    }
    const senderOrigin = strictOrigin(sender.url || "");
    const u = typeof msg.username === "string" ? msg.username.trim().slice(0, 256) : "";
    if (senderOrigin && msg.origin === senderOrigin && u) {
      recentUserByTab.set(sender.tab.id, { origin: senderOrigin, username: u, at: Date.now() });
    }
    return undefined;
  }
  if (msg.type === "autofill_save_candidate") {
    if (
      sender.frameId !== 0 ||
      !sender.tab ||
      !Number.isInteger(sender.tab.id) ||
      sender.tab.incognito !== false ||
      sender.tab.active !== true
    ) {
      return undefined;
    }
    const senderOrigin = strictOrigin(sender.url || "");
    if (!senderOrigin || msg.origin !== senderOrigin) return undefined;
    const password = typeof msg.password === "string" ? msg.password : "";
    if (!password || password.length > 512) return undefined;
    let username = typeof msg.username === "string" ? msg.username.trim().slice(0, 256) : "";
    if (!username) {
      const remembered = recentUserByTab.get(sender.tab.id);
      if (remembered && remembered.origin === senderOrigin && Date.now() - remembered.at < 120000) {
        username = remembered.username;
      }
    }
    recentUserByTab.delete(sender.tab.id);
    if (nativePort) {
      try {
        nativePort.postMessage({
          type: "autofill_save_candidate",
          origin: senderOrigin,
          username,
          password,
          isPrivate: false
        });
      } catch (_) {}
    }
    return undefined;
  }
  if (msg.type === "get_dark_config") {
    return waitForDarkConfig();
  }
  if (msg.type === "get_cosmetic") {
    const fallbackHost = typeof msg.host === "string" ? msg.host : "";
    const senderHost = extractHost(sender.url || "") || fallbackHost;
    const senderIncog = Boolean(sender.tab && sender.tab.incognito);
    return waitForConfig().then(() => {
      const resp = buildCosmeticResponse(senderHost, senderIncog);
      if (!resp.css) return resp;
      // Inject as user stylesheet from background so strict page CSP `style-src` cannot block it
      if (sender.tab && typeof sender.tab.id === "number" && browser.tabs && browser.tabs.insertCSS) {
        const opts = {
          code: resp.css,
          cssOrigin: "user",
          runAt: "document_start"
        };
        if (typeof sender.frameId === "number") {
          opts.frameId = sender.frameId;
        }
        return browser.tabs
          .insertCSS(sender.tab.id, opts)
          .then(() => ({ css: "", injected: true }))
          .catch(() => resp);
      }
      return resp;
    });
  }
  return undefined;
});

function scheduleReconnect() {
  if (reconnectTimer) return;
  const delay = reconnectDelayMs;
  reconnectDelayMs = Math.min(reconnectDelayMs * 2, 2000);
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    connectToApp();
  }, delay);
}

function connectToApp() {
  try {
    const port = browser.runtime.connectNative("quell_shield");
    nativePort = port;
    let pendingDelivery = null;
    port.onMessage.addListener((msg) => {
      if (msg && msg.type === "config") {
        reconnectDelayMs = 500;
        applyConfig(msg.config);
      } else if (msg && msg.type === "dark_config" && msg.config && typeof msg.config === "object") {
        darkConfig = msg.config;
        darkConfigReady = true;
        syncDarkPrepaintCss(darkConfig);
        if (darkConfigWaiters.length > 0) {
          const w = darkConfigWaiters;
          darkConfigWaiters = [];
          for (const fn of w) fn(darkConfig);
        }
        try {
          if (browser.storage && browser.storage.local) {
            browser.storage.local.set({ quell_dark_config: darkConfig }).catch(() => {});
          }
        } catch (_) {}
        const pushToAllTabs = () => {
          browser.tabs.query({}).then(tabs => {
            for (const t of tabs) {
              if (t && typeof t.id === "number") {
                browser.tabs.sendMessage(t.id, { type: "quell_dark_update", config: darkConfig }, { frameId: 0 }).catch(() => {});
              }
            }
          }).catch(() => {});
        };
        pushToAllTabs();
        setTimeout(pushToAllTabs, 700);
      } else if (msg?.type === "user_scripts" && Array.isArray(msg.items)) {
        applyUserScripts(msg.items, msg.changedId).then(failed => {
          if (port === nativePort) port.postMessage({type:"script_status", failed});
        }).catch(() => {});
      } else if (msg?.type === "delete_script_storage" && Number.isInteger(msg.id) && msg.id > 0) {
        applyUserScripts([], msg.id, true).catch(() => {});
      } else if (msg && msg.type === "store_state" && msg.state && typeof msg.state === "object") {
        broadcastStoreState(msg.state);
      } else if (msg?.type === "autofill_cancel" && Number.isInteger(msg.webTab)) {
        if (pendingDelivery?.webTab === msg.webTab && pendingDelivery.request === msg.request) pendingDelivery = null;
        browser.tabs.sendMessage(msg.webTab, {type:"autofill_cancel",docKey:msg.docKey}, {frameId:0}).catch(() => {});
      } else if (msg?.type === "translate_batch_result" && typeof msg.reqId === "string") {
        const cb = pendingTranslateReqs.get(msg.reqId);
        if (cb) {
          pendingTranslateReqs.delete(msg.reqId);
          cb({ translations: Array.isArray(msg.translations) ? msg.translations : [], detectedLang: msg.detectedLang || null });
        }
      } else if (msg?.type === "translate_start" && typeof msg.targetLang === "string") {
        browser.tabs.query({ active: true }).then(tabs => {
          const tab = tabs.find(t => t.active === true);
          if (!tab) {
            if (port === nativePort) port.postMessage({ type: "translate_done", ok: false, count: 0, targetLang: msg.targetLang });
            return;
          }
          return browser.tabs.sendMessage(tab.id, { type: "quell_translate_start", targetLang: msg.targetLang }, { frameId: 0 })
            .then(res => {
              if (port === nativePort) {
                port.postMessage({
                  type: "translate_done",
                  ok: Boolean(res && res.ok),
                  count: (res && res.count) || 0,
                  targetLang: msg.targetLang
                });
              }
            });
        }).catch(() => {
          if (port === nativePort) {
            try { port.postMessage({ type: "translate_done", ok: false, count: 0, targetLang: msg.targetLang }); } catch (_) {}
          }
        });
      } else if (msg?.type === "translate_restore") {
        browser.tabs.query({ active: true }).then(tabs => {
          const tab = tabs.find(t => t.active === true);
          if (tab) return browser.tabs.sendMessage(tab.id, { type: "quell_translate_restore" }, { frameId: 0 });
        }).catch(() => {});
      } else if (msg?.type === "autofill_scan") {
        scanActiveLogins();
      } else if (msg?.type === "autofill_apply" && typeof msg.isPrivate === "boolean") {
        const {webTab, docKey, request, isPrivate, continuation} = msg;
        const targetOrigin = strictOrigin(msg.origin);
        const result = status => {
          if (port === nativePort) {
            try { port.postMessage({type:"autofill_result", request, isPrivate, status}); } catch (_) {}
          }
        };
        if (!targetOrigin || targetOrigin !== msg.origin || !Number.isInteger(webTab) ||
            !/^[a-f0-9]{32}$/.test(docKey)) return result("failed");
        const delivery = {webTab, request, deadline:Date.now() + 2000};
        pendingDelivery = delivery;
        browser.tabs.query({active:true}).then(tabs => {
          if (pendingDelivery !== delivery) return;
          pendingDelivery = null;
          if (Date.now() > delivery.deadline) return result("failed");
          const tab = tabs.find(t => t.id === webTab && t.active === true &&
            t.incognito === isPrivate && strictOrigin(t.url) === targetOrigin);
          if (!tab || port !== nativePort) return result("failed");
          return browser.tabs.sendMessage(tab.id, {
            type:"autofill_apply", origin:targetOrigin, isPrivate, docKey, continuation,
            username:msg.username, password:msg.password
          }, {frameId:0}).then(res => result(res?.status || "failed"));
        }).catch(() => result("failed"));
      }
    });
    port.onDisconnect.addListener(() => {
      if (nativePort === port) {
        nativePort = null;
        scheduleReconnect();
      }
    });
    port.postMessage({ type: "ready" });
    if (pendingBlocked > 0) flushBlocked();
    scanActiveLogins();
  } catch (_) {
    scheduleReconnect();
  }
}

connectToApp();
