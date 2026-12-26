"use strict";

(function () {
  if (!window.location || !window.location.hostname) return;
  browser.runtime
    .sendMessage({ type: "get_cosmetic", host: window.location.hostname })
    .then((res) => {
      if (!res || !res.css) return;
      try {
        if ("adoptedStyleSheets" in document && typeof CSSStyleSheet === "function") {
          const sheet = new CSSStyleSheet();
          sheet.replaceSync(res.css);
          document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
          return;
        }
      } catch (_) {}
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
    })
    .catch(() => {});
})();
