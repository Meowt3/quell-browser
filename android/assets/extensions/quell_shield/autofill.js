"use strict";

(function () {
  if (window.top !== window) return;
  const proto = (window.location.protocol || "").toLowerCase();
  if (proto !== "https:" && proto !== "http:") return;
  if (!window.location.origin || window.location.origin === "null") return;

  let lastReportedHasPw = null;
  let lastReportedOrigin = null;
  let scanTimer = null;

  function isUsableInput(el) {
    if (!el || el.nodeType !== 1 || el.tagName !== "INPUT") return false;
    if (el.disabled || el.readOnly) return false;
    if (el.closest('[aria-hidden="true"], [inert]')) return false;
    if (typeof el.checkVisibility === "function") {
      try {
        if (!el.checkVisibility({ opacityProperty: true, visibilityProperty: true })) return false;
      } catch (_) {}
    }
    let cur = el;
    while (cur && cur.nodeType === 1) {
      const cs = window.getComputedStyle(cur);
      if (!cs || cs.display === "none" || cs.visibility === "hidden" || cs.opacity === "0") return false;
      cur = cur.parentElement;
    }
    const r = el.getBoundingClientRect();
    return r.width > 12 && r.height > 12;
  }

  function findPasswordInputs() {
    const out = [];
    for (const el of document.querySelectorAll('input[type="password"]')) {
      if (el.type === "password" && isUsableInput(el)) out.push(el);
    }
    return out;
  }

  function findUsernameInput(pwEl) {
    const form = pwEl && pwEl.form;
    const scope = form || (pwEl && pwEl.closest && pwEl.closest("main, section, article, [role='dialog']")) || document;
    const candidates = Array.from(
      scope.querySelectorAll(
        'input[autocomplete~="username" i], input[type="email"], input[type="text"], input[type="tel"], input:not([type])'
      )
    ).filter((el) => {
      if (!isUsableInput(el) || el === pwEl) return false;
      const t = (el.getAttribute("type") || "text").toLowerCase();
      if (t === "password" || t === "hidden" || t === "checkbox" || t === "radio" || t === "search" || t === "submit" || t === "button") {
        return false;
      }
      const ac = (el.getAttribute("autocomplete") || "").toLowerCase();
      if (ac.includes("one-time-code")) return false;
      const im = (el.getAttribute("inputmode") || "").toLowerCase();
      if (im === "search") return false;
      if ((el.name || "").toLowerCase() === "q") return false;
      const role = (el.getAttribute("role") || "").toLowerCase();
      if (role === "searchbox" || role === "combobox") return false;
      if (el.closest('[role="search"]')) return false;
      return true;
    });
    if (candidates.length === 0) return null;

    const acUser = candidates.find((el) => (el.getAttribute("autocomplete") || "").toLowerCase().includes("username"));
    if (acUser) return acUser;

    const beforePw = pwEl && pwEl !== document.body
      ? candidates.filter((el) => Boolean(el.compareDocumentPosition(pwEl) & Node.DOCUMENT_POSITION_FOLLOWING))
      : candidates;
    const pool = form ? candidates : (beforePw.length > 0 ? beforePw : candidates);

    const emailType = pool.find((el) => (el.getAttribute("type") || "").toLowerCase() === "email");
    if (emailType) return emailType;

    const hintRe = /(?:^|[^a-zа-яё0-9])(?:user(?:name)?|login|e-?mail|phone|account|логин|почт[а-яё0-9_]*|тел(?:ефон[а-яё0-9_]*)?|аккаунт[а-яё0-9_]*)(?:$|[^a-zа-яё0-9])/i;
    const hinted = pool.find((el) =>
      hintRe.test((el.name || "") + " " + (el.id || "") + " " + (el.placeholder || "") + " " + (el.getAttribute("aria-label") || ""))
    );
    if (hinted) return hinted;

    if (pwEl && pwEl !== document.body && beforePw.length > 0) {
      return beforePw[beforePw.length - 1];
    }
    return form ? candidates[0] : null;
  }

  function setNativeValue(el, value) {
    const desc = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value");
    if (desc && typeof desc.set === "function") {
      desc.set.call(el, value);
    } else {
      el.value = value;
    }
    try {
      const ev = typeof InputEvent === "function"
        ? new InputEvent("input", { bubbles: true, cancelable: true, inputType: "insertReplacementText", data: value })
        : new Event("input", { bubbles: true, cancelable: true });
      el.dispatchEvent(ev);
    } catch (_) {
      try { el.dispatchEvent(new Event("input", { bubbles: true, cancelable: true })); } catch (_) {}
    }
    try {
      el.dispatchEvent(new Event("change", { bubbles: true, cancelable: true }));
    } catch (_) {}
  }

  function reportFormState(force) {
    if (document.visibilityState !== "visible") return;
    const curOrigin = window.location.origin;
    if (!curOrigin || curOrigin === "null") return;
    const hasPw = findPasswordInputs().length > 0;
    if (!force && hasPw === lastReportedHasPw && curOrigin === lastReportedOrigin) return;
    lastReportedHasPw = hasPw;
    lastReportedOrigin = curOrigin;
    try {
      browser.runtime.sendMessage({
        type: "autofill_form_detected",
        hasPasswordField: hasPw,
        origin: curOrigin
      }).catch(() => {});
    } catch (_) {}
  }

  function scheduleScan() {
    if (scanTimer !== null) return;
    scanTimer = setTimeout(() => {
      scanTimer = null;
      reportFormState(false);
    }, 250);
  }

  function applyNow(msg) {
    if (window.top !== window || document.visibilityState !== "visible") return { filled: false };
    if (typeof msg.origin !== "string" || window.location.origin !== msg.origin) return { filled: false };
    const username = typeof msg.username === "string" ? msg.username : "";
    const password = typeof msg.password === "string" ? msg.password : "";
    const pws = findPasswordInputs();
    const activeEl = document.activeElement;
    const pwEl = pws.includes(activeEl) ? activeEl : pws[0];
    if (!pwEl && !username) return { filled: false };
    let userFilled = false;
    let passFilled = false;
    if (pwEl) {
      const userEl = username ? findUsernameInput(pwEl) : null;
      if (userEl) {
        setNativeValue(userEl, username);
        userFilled = true;
      }
      if (password && pwEl.type === "password") {
        setNativeValue(pwEl, password);
        passFilled = true;
      }
      try { pwEl.focus(); } catch (_) {}
    } else if (username) {
      // Multi-step login page (e.g. email first, password on next screen)
      const userEl = findUsernameInput(document.body);
      if (userEl) {
        setNativeValue(userEl, username);
        userFilled = true;
        try { userEl.focus(); } catch (_) {}
      }
    }
    return { filled: userFilled || passFilled, userFilled, passFilled };
  }

  function waitForVisibleAndApply(msg) {
    if (document.visibilityState === "visible") {
      return Promise.resolve(applyNow(msg));
    }
    return new Promise((resolve) => {
      let done = false;
      const finish = (res) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        document.removeEventListener("visibilitychange", onVis);
        window.removeEventListener("pagehide", onHide);
        resolve(res);
      };
      const onVis = () => {
        if (document.visibilityState === "visible") finish(applyNow(msg));
      };
      const onHide = () => finish({ filled: false });
      const timer = setTimeout(() => finish({ filled: false }), 1000);
      document.addEventListener("visibilitychange", onVis);
      window.addEventListener("pagehide", onHide, { once: true });
    });
  }

  browser.runtime.onMessage.addListener((msg, sender) => {
    if (!msg || !sender || sender.id !== browser.runtime.id || sender.tab) return undefined;
    if (msg.type === "autofill_apply") {
      if (window.top !== window) return Promise.resolve({ filled: false });
      if (typeof msg.isPrivate !== "boolean" || browser.extension.inIncognitoContext !== msg.isPrivate) {
        return Promise.resolve({ filled: false });
      }
      if (typeof msg.origin !== "string" || window.location.origin !== msg.origin) {
        return Promise.resolve({ filled: false });
      }
      return waitForVisibleAndApply(msg);
    }
    return undefined;
  });

  const observer = new MutationObserver(() => scheduleScan());
  if (document.documentElement) {
    observer.observe(document.documentElement, { childList: true, subtree: true });
  }
  window.addEventListener("focusin", () => scheduleScan(), true);
  window.addEventListener("pageshow", () => {
    lastReportedHasPw = null;
    scheduleScan();
  });
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible") {
      lastReportedHasPw = null;
      reportFormState(true);
    }
  });
  reportFormState(true);
})();
