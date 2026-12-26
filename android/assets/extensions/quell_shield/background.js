"use strict";

let enabled = true;
let domains = new Set();
let thirdPartyDomains = new Set();
let allowDomains = new Set();
let whitelist = new Set();
let urlPatterns = [];
let cosmeticCss = "";
let domainCosmetic = new Map();
let configLoaded = false;
let configWaiters = [];

let pendingBlocked = 0;
let flushTimer = null;
let nativePort = null;

function sendDebug(msg) {
  if (!nativePort) return;
  try {
    nativePort.postMessage({ type: "debug", msg: String(msg) });
  } catch (_) {}
}

function normalizeHost(raw) {
  if (!raw) return "";
  return raw.toLowerCase().replace(/^www\./, "");
}

function hostMatchesSet(host, set) {
  let cur = host;
  while (cur) {
    if (set.has(cur)) return true;
    const dot = cur.indexOf(".");
    if (dot === -1) return false;
    cur = cur.slice(dot + 1);
  }
  return false;
}

function registrableDomain(host) {
  const parts = host.split(".");
  if (parts.length <= 2) return host;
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
  const count = pendingBlocked;
  pendingBlocked = 0;
  flushTimer = null;
  if (count > 0 && nativePort) {
    try {
      nativePort.postMessage({ type: "blocked", count });
    } catch (_) {}
  }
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
  const reqHost = extractHost(details.url);
  if (!reqHost) return false;

  const pageUrl = details.documentUrl || details.originUrl || details.initiator || "";
  const pageHost = extractHost(pageUrl);
  if (pageHost && hostMatchesSet(normalizeHost(pageHost), whitelist)) {
    return false;
  }
  if (hostMatchesSet(reqHost, allowDomains)) {
    return false;
  }
  if (hostMatchesSet(reqHost, domains)) {
    return true;
  }
  if (pageHost && registrableDomain(reqHost) !== registrableDomain(pageHost)) {
    if (hostMatchesSet(reqHost, thirdPartyDomains)) {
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
        reportBlocked();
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

browser.runtime.onMessage.addListener((msg) => {
  if (!msg) return undefined;
  if (msg.type === "debug" && msg.msg) {
    sendDebug(`cs: ${msg.msg}`);
    return undefined;
  }
  if (msg.type === "get_cosmetic") {
    return waitForConfig().then(() => buildCosmeticResponse(msg.host));
  }
  return undefined;
});

function connectToApp() {
  try {
    nativePort = browser.runtime.connectNative("quell_shield");
    nativePort.onMessage.addListener((msg) => {
      if (msg && msg.type === "config") {
        applyConfig(msg.config);
      }
    });
    nativePort.postMessage({ type: "ready" });
  } catch (_) {}
}

connectToApp();
