"use strict";

let enabled = true;
let domains = new Set();
let thirdPartyDomains = new Set();
let allowDomains = new Set();
let whitelist = new Set();
let urlPatterns = [];
let hostPathRules = [];
let cosmeticCss = "";
let domainCosmetic = new Map();
let configLoaded = false;
let configWaiters = [];

let pendingBlocked = 0;
let flushTimer = null;
let nativePort = null;
let reconnectTimer = null;
let reconnectDelayMs = 500;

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

function isIpv4(host) {
  return /^\d{1,3}(\.\d{1,3}){3}$/.test(host);
}

function registrableDomain(host) {
  const clean = host.replace(/\.+$/, "");
  if (isIpv4(clean)) return clean;
  const parts = clean.split(".");
  if (parts.length <= 2) return clean;
  const last1 = parts[parts.length - 1];
  const last2 = parts[parts.length - 2];
  const take =
    last1.length === 2 &&
    (last2 === "co" || last2 === "com" || last2 === "org" || last2 === "net" || last2 === "gov" || last2 === "ac")
      ? 3
      : 2;
  return parts.slice(parts.length - take).join(".");
}

function extractHost(urlStr) {
  try {
    return new URL(urlStr).hostname.toLowerCase();
  } catch (_) {
    return "";
  }
}

function applyConfig(cfg) {
  try {
    if (!cfg || typeof cfg !== "object") return;
    enabled = Boolean(cfg.enabled);
    domains = new Set(Array.isArray(cfg.domains) ? cfg.domains : []);
    thirdPartyDomains = new Set(Array.isArray(cfg.third_party_domains) ? cfg.third_party_domains : []);
    allowDomains = new Set(Array.isArray(cfg.allow_domains) ? cfg.allow_domains : []);
    whitelist = new Set(Array.isArray(cfg.whitelist) ? cfg.whitelist.map(normalizeHost) : []);
    urlPatterns = Array.isArray(cfg.url_patterns) ? cfg.url_patterns : [];
    hostPathRules = [];
    if (Array.isArray(cfg.host_path_rules)) {
      for (const raw of cfg.host_path_rules) {
        if (typeof raw !== "string") continue;
        const tpOnly = raw.startsWith("tp|");
        const body = tpOnly ? raw.slice(3) : raw;
        const slash = body.indexOf("/");
        if (slash > 0) {
          hostPathRules.push({
            host: body.slice(0, slash).toLowerCase(),
            path: body.slice(slash).toLowerCase(),
            tpOnly
          });
        }
      }
    }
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
      `cfg ok en=${enabled} dom=${domains.size} tp=${thirdPartyDomains.size} pat=${urlPatterns.length} dcos=${domainCosmetic.size}`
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
  let parsedUrl = null;
  try {
    parsedUrl = new URL(details.url);
  } catch (_) {
    return false;
  }
  const reqHost = parsedUrl.hostname.toLowerCase().replace(/\.+$/, "");
  if (!reqHost) return false;

  const pageUrl = details.documentUrl || details.originUrl || details.initiator || "";
  const pageHost = extractHost(pageUrl).replace(/\.+$/, "");
  if (pageHost && hostMatchesSet(normalizeHost(pageHost), whitelist)) {
    return false;
  }
  // Check top-level ancestor for subresources inside third-party iframes on whitelisted pages
  if (Array.isArray(details.frameAncestors) && details.frameAncestors.length > 0) {
    const topFrame = details.frameAncestors[details.frameAncestors.length - 1];
    const topHost = extractHost(topFrame && topFrame.url ? topFrame.url : "").replace(/\.+$/, "");
    if (topHost && hostMatchesSet(normalizeHost(topHost), whitelist)) {
      return false;
    }
  }
  if (hostMatchesSet(reqHost, allowDomains)) {
    return false;
  }
  if (hostMatchesSet(reqHost, domains)) {
    return true;
  }
  const isThirdParty = Boolean(pageHost && registrableDomain(reqHost) !== registrableDomain(pageHost));
  if (isThirdParty && hostMatchesSet(reqHost, thirdPartyDomains)) {
    return true;
  }
  const pathAndQuery = (parsedUrl.pathname + parsedUrl.search).toLowerCase();
  for (let i = 0; i < hostPathRules.length; i++) {
    const rule = hostPathRules[i];
    if (rule.tpOnly && !isThirdParty) continue;
    if (hostMatchesSuffix(reqHost, rule.host) && pathAndQuery.startsWith(rule.path)) {
      return true;
    }
  }
  const lower = details.url.toLowerCase();
  for (let i = 0; i < urlPatterns.length; i++) {
    if (lower.indexOf(urlPatterns[i]) !== -1) {
      return true;
    }
  }
  return false;
}

browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    try {
      if (shouldBlockRequest(details)) {
        // Never persist private-browsing block counts to disk
        if (!details.incognito) {
          reportBlocked();
        }
        return { cancel: true };
      }
    } catch (e) {
      sendDebug(`req err: ${e && e.message ? e.message : e}`);
    }
    return {};
  },
  {
    urls: ["http://*/*", "https://*/*"],
    types: ["script", "stylesheet", "xmlhttprequest", "image", "sub_frame", "beacon", "ping", "object", "media", "other"]
  },
  ["blocking"]
);

function waitForConfig() {
  if (configLoaded) return Promise.resolve();
  return new Promise((resolve) => {
    let done = false;
    const finish = () => {
      if (done) return;
      done = true;
      resolve();
    };
    configWaiters.push(finish);
    setTimeout(finish, 1500);
  });
}

function buildCosmeticResponse(rawHost) {
  const host = normalizeHost(rawHost || "");
  if (!enabled || (host && hostMatchesSet(host, whitelist))) {
    return { css: "" };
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
  return { css };
}

browser.runtime.onMessage.addListener((msg, sender) => {
  if (!msg || !sender || sender.id !== browser.runtime.id) return undefined;
  if (msg.type === "debug" && msg.msg) {
    sendDebug(`cs: ${msg.msg}`);
    return undefined;
  }
  if (msg.type === "get_cosmetic") {
    const senderHost = extractHost(sender.url || "") || msg.host || "";
    return waitForConfig().then(() => {
      const resp = buildCosmeticResponse(senderHost);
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
    port.onMessage.addListener((msg) => {
      if (msg && msg.type === "config") {
        reconnectDelayMs = 500;
        applyConfig(msg.config);
      }
    });
    port.onDisconnect.addListener(() => {
      if (nativePort === port) {
        nativePort = null;
        scheduleReconnect();
      }
    });
    port.postMessage({ type: "ready" });
  } catch (_) {
    scheduleReconnect();
  }
}

connectToApp();
