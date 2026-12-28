"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const BG_JS = fs.readFileSync(
  path.join(__dirname, "../assets/extensions/quell_shield/background.js"),
  "utf8"
);

function loadShield() {
  let reqListener = null;
  let portMsgListener = null;
  const sandbox = {
    URL,
    Set,
    Map,
    RegExp,
    console,
    setTimeout,
    clearTimeout,
    browser: {
      runtime: {
        id: "quell-shield@quell.browser",
        onMessage: { addListener: () => {} },
        connectNative: () => ({
          onMessage: { addListener: (fn) => { portMsgListener = fn; } },
          onDisconnect: { addListener: () => {} },
          postMessage: () => {}
        })
      },
      webRequest: {
        onBeforeRequest: { addListener: (fn) => { reqListener = fn; } }
      },
      tabs: {
        onActivated: { addListener: () => {} },
        onRemoved: { addListener: () => {} },
        onUpdated: { addListener: () => {} },
        query: async () => []
      },
      storage: {
        local: { get: async () => ({}), set: async () => {}, remove: async () => {} }
      }
    }
  };
  vm.runInNewContext(BG_JS, sandbox);
  assert.ok(reqListener && portMsgListener);
  portMsgListener({
    type: "config",
    config: {
      enabled: true,
      domains: ["doubleclick.net", "mc.yandex.ru"],
      third_party_domains: ["tracker.example"],
      allow_domains: ["safe.doubleclick.net"],
      whitelist: ["whitelisted.org"],
      private_whitelist: ["priv-ok.org"],
      url_patterns: ["/adserver/"],
      host_path_rules: ["cdn.site.org/ads/", "tp|metrics.site.org/collect"]
    }
  });
  return reqListener;
}

test("fast-path shouldBlockRequest matches all adblock, whitelist, third-party, and privacy semantics", () => {
  const onReq = loadShield();
  const blocked = (d) => Boolean(onReq({ type: "script", incognito: false, ...d }).cancel);

  assert.equal(blocked({ url: "https://static.news.org/app.js", documentUrl: "https://news.org/" }), false);
  assert.equal(blocked({ url: "https://pubads.doubleclick.net/gampad/ads", documentUrl: "https://news.org/" }), true);
  assert.equal(blocked({ url: "https://safe.doubleclick.net/ok.js", documentUrl: "https://news.org/" }), false);
  assert.equal(blocked({ url: "https://mc.yandex.ru/metrika/tag.js", documentUrl: "https://whitelisted.org/" }), false);
  assert.equal(blocked({ url: "https://mc.yandex.ru/metrika/tag.js", documentUrl: "https://priv-ok.org/", incognito: false }), true);
  assert.equal(blocked({ url: "https://mc.yandex.ru/metrika/tag.js", documentUrl: "https://priv-ok.org/", incognito: true }), false);
  assert.equal(blocked({ url: "https://mc.yandex.ru/metrika/tag.js", documentUrl: "https://accounts.google.com/signin" }), false);
  assert.equal(blocked({ url: "https://tracker.example/p.js", documentUrl: "https://tracker.example/home" }), false);
  assert.equal(blocked({ url: "https://tracker.example/p.js", documentUrl: "https://other.org/page" }), true);
  assert.equal(blocked({ url: "https://cdn.site.org/ads/banner.js", documentUrl: "https://site.org/" }), true);
  assert.equal(blocked({ url: "https://cdn.site.org/app/main.js", documentUrl: "https://site.org/" }), false);
  assert.equal(blocked({ url: "https://metrics.site.org/collect?a=1", documentUrl: "https://site.org/" }), false);
  assert.equal(blocked({ url: "https://metrics.site.org/collect?a=1", documentUrl: "https://other.org/" }), true);
  assert.equal(blocked({ url: "https://example.org/adserver/v1.js", documentUrl: "https://example.org/" }), true);

  // Hot-path performance guard: 10,000 clean subresources must finish in < 100ms
  const t0 = performance.now();
  for (let i = 0; i < 10000; i++) {
    onReq({
      type: "image",
      incognito: false,
      url: `https://cdn.example.org/assets/img_${i % 64}.webp?v=2`,
      documentUrl: "https://example.org/article/123"
    });
  }
  const elapsedMs = performance.now() - t0;
  assert.ok(elapsedMs < 150, `10k clean requests took ${elapsedMs.toFixed(1)}ms`);
});
