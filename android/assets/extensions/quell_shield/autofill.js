"use strict";

(function () {
  if (window.top !== window) return;
  const proto = (window.location.protocol || "").toLowerCase();
  if (proto !== "https:" && proto !== "http:") return;
  if (!window.location.origin || window.location.origin === "null") return;

  const docKey = Array.from(crypto.getRandomValues(new Uint8Array(16)),
    b => b.toString(16).padStart(2, "0")).join("");
  let lastStage = null;
  let scanTimer = null;
  let lastAutofilled = null;
  let lastEditedUser = "";
  let lastEditedPwEl = null;
  let lastEditedPwVal = "";
  let lastReportedKey = "";
  let lastReportedAt = 0;
  let lastReportedClearTimer = null;

  function isUsableInput(el) {
    if (!el || el.nodeType !== 1 || el.tagName !== "INPUT") return false;
    if (el.disabled || el.readOnly) return false;
    if (el.closest('[aria-hidden="true"], [inert], [hidden]')) return false;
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

  function sameTarget(el) {
    const form = el.form;
    if (el.hasAttribute("href") || el.closest("a[href]")) return false;
    const baseTarget = (document.querySelector("base[target]")?.getAttribute("target") || "").trim();
    const safe = (action, where) => {
      const cleanAction = typeof action === "string" ? action.trim() : "";
      const url = new URL(cleanAction || location.href, document.baseURI);
      const effTarget = (where == null || where === "" ? baseTarget : where).trim();
      return url.origin === location.origin && url.protocol === location.protocol &&
        !url.username && !url.password && (!effTarget || effTarget === "_self");
    };
    if (!form) return !el.hasAttribute("formaction") && !el.hasAttribute("formtarget");
    try {
      const formAction = Element.prototype.getAttribute.call(form, "action");
      const formTarget = Element.prototype.getAttribute.call(form, "target");
      if (!safe(formAction, formTarget)) return false;
      const elementsGetter = Object.getOwnPropertyDescriptor(HTMLFormElement.prototype, "elements")?.get;
      const controls = Array.from(elementsGetter ? elementsGetter.call(form) : form.querySelectorAll("button,input"));
      // HTMLFormElement.elements excludes <input type="image"> per HTML spec; check them too
      for (const imgBtn of form.querySelectorAll('input[type="image"][formaction], input[type="image"][formtarget]')) {
        controls.push(imgBtn);
      }
      return controls.every(btn =>
        (!btn.hasAttribute("formaction") && !btn.hasAttribute("formtarget")) ||
        safe(btn.getAttribute("formaction") ?? formAction, btn.getAttribute("formtarget") ?? formTarget));
    } catch (_) { return false; }
  }

  const ac = el => (el.getAttribute("autocomplete") || "").toLowerCase().split(/\s+/);
  const scopeOf = el => el.form || el.closest('[role="dialog"], [role="form"], main, section') || document;
  const blocked = /(?:sign[\s_-]?up|register|registration|forgot|reset|recovery|recover-password|newsletter|subscribe|checkout|payment|создать аккаунт|регистрац|восстанов|подписаться)/i;
  const signIn = /(?:log[\s_-]?in|sign[\s_-]?in|auth(?:enticate)?|вход|войти|авторизац)/i;
  const nextText = /^(?:next|continue|далее|дальше|продолжить|weiter|continuer|siguiente|continuar|avanti|suivant|volgende|próximo|次へ|다음|下一步|التالي)\s*[→›»]?$/i;
  function stepLabel(btn) {
    return (btn.innerText || btn.textContent || btn.value || btn.getAttribute("aria-label") || "").trim();
  }
  function nextButton(user) {
    // A section often contains just the identifier. The footer may belong to
    // its enclosing form or to the same single-form sign-in surface.
    const surface = '[role="dialog"],dialog,[role="form"],main,[role="main"]';
    const wizard = user.closest(surface) || user.closest("section") || document;
    const owner = user.form;
    const scope = owner && !wizard.contains(owner) ? owner :
      wizard.querySelectorAll("form").length > 1 ? scopeOf(user) : wizard;
    const controls = 'button,[role="button"],input[type="submit"],input[type="button"]';
    const buttons = Array.from(scope.querySelectorAll(controls)).filter(btn =>
      (!btn.form || btn.form === owner) && btn.closest("form") === (btn.form || null) &&
      btn.closest(surface) === user.closest(surface) && nextText.test(stepLabel(btn)) &&
      !btn.matches(":disabled") && !btn.closest('[inert],[hidden],[aria-hidden="true"],[aria-disabled="true"]') &&
      sameTarget(btn) && btn.getBoundingClientRect().width > 0 && btn.getBoundingClientRect().height > 0 &&
      getComputedStyle(btn).visibility === "visible" && getComputedStyle(btn).opacity !== "0");
    if (buttons.length !== 1) return null;
    const button = buttons[0];
    const fields = owner?.contains(button) ? owner : scope;
    if (Array.from(fields.querySelectorAll("input")).some(el => el !== user &&
        ["text","email","tel","number","password"].includes(el.type) && isUsableInput(el))) return null;
    return button;
  }

  function identityScore(el, paired) {
    if (!["text","email","tel","number"].includes(el.type)) return 0;
    const tokens = ac(el);
    if (tokens.some(v => /^(?:one-time-code|new-password|current-password|cc-.*)$/.test(v)) ||
        el.inputMode === "search" || el.closest('[role="search"],[role="searchbox"]') || el.name === "q") return 0;
    const hints = [el.name,el.id,el.placeholder,el.getAttribute("aria-label")].join(" ");
    if (/(?:otp|verification|captcha|passcode|coupon|search|newsletter|promo)/i.test(hints)) return 0;
    const username = tokens.includes("username") || /(?:username|user[_-]?id|identifier|логин|login)/i.test(hints);
    const email = el.type === "email" || tokens.includes("email") || /(?:e-?mail|phone|account|почт|телефон)/i.test(hints);
    if (!paired) {
      const form = el.form;
      const context = [location.pathname, form?.id, form?.name, form?.getAttribute("action"),
        (el.closest("main,[role=dialog]") || document).querySelector("h1,h2,legend")?.textContent].join(" ");
      if (blocked.test(context) || (!username && !(email && signIn.test(context)))) return 0;
    }
    if (!isUsableInput(el) || !sameTarget(el)) return 0;
    return username ? 4 : email ? 3 : paired ? 1 : 0;
  }

  function detect() {
    const active = document.activeElement;
    const inputs = Array.from(document.querySelectorAll("input"));
    const passwords = inputs.filter(el => el.type === "password" && isUsableInput(el));
    const pw = passwords.includes(active) ? active :
      passwords.find(el => active?.form && el.form === active.form) || (passwords.length === 1 ? passwords[0] : null);
    if (passwords.length && (!pw || ac(pw).includes("new-password") || ac(pw).includes("one-time-code") ||
        !sameTarget(pw) || passwords.some(other => other !== pw && scopeOf(other) === scopeOf(pw)))) {
      return {stage:"none"};
    }
    if (pw) {
      const pwForm = pw.form;
      const pwCtx = [location.pathname, pwForm?.id, pwForm?.name, pwForm?.getAttribute("action"),
        (pw.closest("main,[role=dialog]") || document).querySelector("h1,h2,legend")?.textContent].join(" ");
      if (blocked.test(pwCtx) && !signIn.test(pwCtx)) return {stage:"none"};
    }
    const scope = pw && scopeOf(pw);
    let user = null, best = 0;
    for (const el of inputs) {
      if (pw && (el.form !== pw.form || !scope.contains(el) ||
          !(el.compareDocumentPosition(pw) & Node.DOCUMENT_POSITION_FOLLOWING))) continue;
      const score = identityScore(el, Boolean(pw));
      if (score && (score > best || el === active)) {
        user = el;
        best = score;
        if (el === active) break;
      }
    }
    if (active?.tagName === "INPUT" && active !== pw && active !== user && isUsableInput(active) &&
        ["email","tel","text","number","search"].includes(active.type)) return {stage:"none"};
    if (pw) return {stage:"password", pw, user};
    return user ? {stage:"username", user} : {stage:"none"};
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
        ? new InputEvent("input", { bubbles: true, cancelable: true, inputType: "insertReplacementText", data: el.type === "password" ? null : value })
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
    const {stage} = detect();
    if (!force && stage === lastStage) return;
    lastStage = stage;
    browser.runtime.sendMessage({type:"autofill_form_detected", stage, docKey, origin:location.origin,
      focused:document.activeElement?.tagName === "INPUT"}).catch(() => { lastStage = null; });
  }

  function scheduleScan() {
    if (scanTimer !== null) return;
    scanTimer = setTimeout(() => {
      scanTimer = null;
      reportFormState(false);
    }, 140);
  }

  let pendingStep = null;

  function stepSignal(stage) {
    browser.runtime.sendMessage({type:"autofill_form_detected", stage, docKey, origin:location.origin})
      .catch(() => {});
  }

  function endStep(notify = false) {
    if (!pendingStep) return;
    clearTimeout(pendingStep.timer);
    pendingStep = null;
    if (notify) stepSignal("cancel");
  }

  function followLogin(user, username) {
    endStep();
    const step = {user, username, timer:null, attempts:0};
    pendingStep = step;
    const advance = () => {
      if (pendingStep !== step) return;
      if (document.visibilityState !== "visible" || user.value !== username || !sameTarget(user)) return endStep(true);
      const {stage, user:detectedUser} = detect();
      if (stage === "password") {
        stepSignal("advance");
        reportFormState(true);
      } else {
        if (stage !== "username" || detectedUser !== user || !user.isConnected ||
            Array.from(document.querySelectorAll('input[autocomplete~="one-time-code" i]')).some(isUsableInput)) return endStep(true);
        const next = nextButton(user);
        if (!next) {
          if (++step.attempts >= 10) return endStep(true);
          step.timer = setTimeout(advance, 100);
          return;
        }
        const form = user.form;
        if (form && next.form === form && next.type === "submit") {
          stepSignal("advance");
          HTMLFormElement.prototype.requestSubmit.call(form, next);
        } else {
          // A JS-only wizard can handle the normal Enter key in its identifier.
          if (document.activeElement !== user) return endStep(true);
          step.awaitingEnter = true;
          stepSignal("enter");
        }
      }
      if (pendingStep === step) step.timer = setTimeout(() => endStep(true), 15000);
    };
    step.timer = setTimeout(advance, 80);
  }

  function isIdentity(field) {
    return field.type === "email" || ac(field).includes("username") ||
      /^(?:user(?:name|[-_]?id)?|e-?mail|phone|identifier|login|account|логин|почт\w*|телефон)$/i.test(field.name || "");
  }

  function identityChanged(e) {
    const field = e.target;
    if (field?.tagName !== "INPUT" || (field !== pendingStep?.user && !isIdentity(field))) return;
    if (pendingStep) {
      if (field.value !== pendingStep.username) endStep(true);
    } else if (e.isTrusted && e.type === "input") {
      // A replacement field can belong to a new document with no local step state.
      stepSignal("cancel");
    }
  }
  window.addEventListener("keydown", e => {
    const step = pendingStep;
    if (!step?.awaitingEnter || !e.isTrusted || e.key !== "Enter") return;
    if (document.activeElement?.tagName === "IFRAME" ||
        e.target !== step.user || step.user.value !== step.username ||
        detect().user !== step.user || !nextButton(step.user)) {
      e.preventDefault();
      e.stopImmediatePropagation();
      return endStep(true);
    }
    step.awaitingEnter = false;
    step.enterConsumed = true;
    step.enterSubmitter = nextButton(step.user);
    setTimeout(() => { step.enterSubmitter = null; step.enterConsumed = false; }, 120);
    stepSignal("advance");
  }, true);
  window.addEventListener("keyup", e => {
    const step = pendingStep;
    if (!step || e.key !== "Enter" || step.awaitingEnter || step.enterConsumed) return;
    if (document.activeElement?.tagName === "IFRAME") endStep(true);
  }, true);
  window.addEventListener("blur", () => {
    if (pendingStep?.awaitingEnter) endStep(true);
  });
  document.addEventListener("input", identityChanged, true);
  document.addEventListener("change", identityChanged, true);
  // A separate manual action between steps may select an entirely different account.
  document.addEventListener("click", e => {
    if (e.isTrusted && !(pendingStep?.enterSubmitter && e.target.closest?.('button,input') === pendingStep.enterSubmitter) &&
        e.target.closest?.('button,a,[role="button"],[role="option"],input[type="submit"]')) {
      endStep();
      stepSignal("cancel");
    }
  }, true);
  window.addEventListener("pagehide", () => endStep());

  function wrongAccount(pw, username) {
    const identities = scopeOf(pw).querySelectorAll('input');
    return Array.from(identities).some(el => el !== pw && el.value &&
      isIdentity(el) && el.value !== username);
  }

  function applyNow(msg) {
    const no = {filled:false, status:"failed"};
    if (window.top !== window || document.visibilityState !== "visible" ||
        location.origin !== msg.origin || msg.docKey !== docKey) return no;
    const {user,pw,stage} = detect();
    const username = msg.username || "";
    if (stage === "none" || Boolean(pw) !== Boolean(msg.password) || pw?.value ||
        (msg.continuation && !pw)) return no;
    if (pw && (msg.continuation || !username) && (wrongAccount(pw, username) ||
        (user && user.value !== username))) return no;
    if (msg.continuation && pendingStep && pendingStep.user.value !== username) return no;
    endStep();
    if (user && username && user.value !== username) {
      user.focus();
      if (!user.isConnected || !identityScore(user, Boolean(pw))) return no;
      setNativeValue(user, username);
      if (user.value !== username) return no;
    }
    if (!pw) {
      if (!username || msg.password || !user) return no;
      followLogin(user, username);
      return {filled:true, status:"username"};
    }
    if (!msg.password || pw.value || detect().pw !== pw) return no;
    pw.focus();
    if (document.visibilityState !== "visible" || !pw.isConnected || pw.type !== "password" ||
        !isUsableInput(pw) || pw.value || !sameTarget(pw) || detect().pw !== pw ||
        (user && username && user.value !== username) || wrongAccount(pw, username)) return no;
    setNativeValue(pw, msg.password);
    if (pw.value === msg.password) {
      if (!browser.extension.inIncognitoContext) {
        lastAutofilled = { origin: location.origin, user: (user?.value || username || "").trim(), pw: msg.password };
      }
      lastEditedPwEl = null;
      lastEditedPwVal = "";
      return {filled:true,status:"password"};
    }
    return no;
  }

  function isSaveIdentityCandidate(el) {
    if (!el || el.tagName !== "INPUT") return false;
    if (!["text", "email", "tel", "number"].includes(el.type)) return false;
    const tokens = ac(el);
    if (tokens.some(v => /^(?:one-time-code|new-password|current-password|cc-.*)$/.test(v)) ||
        el.inputMode === "search" || el.closest('[role="search"],[role="searchbox"]') || el.name === "q") {
      return false;
    }
    const hints = [el.name, el.id, el.placeholder, el.getAttribute("aria-label")].join(" ");
    if (/(?:otp|verification|captcha|passcode|passw|парол|coupon|search|promo|cvv|cvc|card)/i.test(hints)) {
      return false;
    }
    return true;
  }

  function scoreSaveIdentity(el) {
    if (!isSaveIdentityCandidate(el)) return 0;
    const tokens = ac(el);
    const hints = [el.name, el.id, el.placeholder, el.getAttribute("aria-label")].join(" ");
    if (tokens.includes("username") || /(?:username|user[_-]?id|identifier|логин|login)/i.test(hints)) return 4;
    if (el.type === "email" || tokens.includes("email") || /(?:e-?mail|phone|account|почт|телефон)/i.test(hints)) return 3;
    return 1;
  }

  function findSubmitUsername(pw) {
    const scope = (pw && scopeOf(pw)) || document;
    let bestEl = null, bestScore = 0;
    for (const el of scope.querySelectorAll("input")) {
      if (el === pw || el.type === "password" || el.type === "hidden") continue;
      if (!isUsableInput(el)) continue;
      const val = (el.value || "").trim();
      if (!val || val.length > 256) continue;
      const score = scoreSaveIdentity(el);
      if (score > bestScore) {
        bestScore = score;
        bestEl = el;
      }
    }
    // Prefer a remembered explicit identity from step 1 over a weak score=1 generic text field.
    if (bestScore >= 3 && bestEl) return bestEl.value.trim().slice(0, 256);
    if (lastEditedUser) return lastEditedUser.slice(0, 256);
    return (bestEl ? bestEl.value.trim() : "").slice(0, 256);
  }

  function maybeOfferSave(formHint, fromPagehide = false) {
    if (browser.extension.inIncognitoContext) return;
    if (window.top !== window) return;
    if (!fromPagehide && document.visibilityState !== "visible") return;
    const scope = formHint || (lastEditedPwEl && scopeOf(lastEditedPwEl)) || document;
    const pwInputs = Array.from(scope.querySelectorAll("input")).filter(el => el.type === "password" && el.value && isUsableInput(el));
    const pwEl = (lastEditedPwEl && lastEditedPwEl.isConnected && lastEditedPwEl.value)
      ? lastEditedPwEl
      : (pwInputs.length ? pwInputs[pwInputs.length - 1] : null);
    const password = (pwEl ? pwEl.value : lastEditedPwVal) || "";
    if (!password || password.length > 512) return;
    // Ignore one-time-code / PIN-only fields
    if (pwEl && ac(pwEl).includes("one-time-code")) return;
    const username = findSubmitUsername(pwEl);
    if (lastAutofilled && lastAutofilled.origin === location.origin &&
        lastAutofilled.pw === password && (!username || lastAutofilled.user === username)) {
      return;
    }
    const key = location.origin + "\0" + username + "\0" + password;
    const now = Date.now();
    if (key === lastReportedKey && now - lastReportedAt < 10000) return;
    lastReportedKey = key;
    lastReportedAt = now;
    if (lastReportedClearTimer) clearTimeout(lastReportedClearTimer);
    lastReportedClearTimer = setTimeout(() => {
      lastReportedKey = "";
      lastReportedAt = 0;
      lastReportedClearTimer = null;
    }, 10500);
    lastEditedPwEl = null;
    lastEditedPwVal = "";
    browser.runtime.sendMessage({
      type: "autofill_save_candidate",
      origin: location.origin,
      username,
      password
    }).catch(() => {});
  }

  function trackUserInput(e) {
    if (browser.extension.inIncognitoContext) return;
    const el = e.target;
    if (!el || el.tagName !== "INPUT") return;
    if (el.type === "password") {
      if (e.isTrusted && el.value) {
        lastEditedPwEl = el;
        lastEditedPwVal = el.value.slice(0, 512);
        if (lastAutofilled && lastAutofilled.pw !== el.value) lastAutofilled = null;
      } else if (!el.value && el === lastEditedPwEl) {
        lastEditedPwVal = "";
      }
    } else if (scoreSaveIdentity(el) >= 3 && el.value) {
      const v = el.value.trim().slice(0, 256);
      if (v) {
        lastEditedUser = v;
        if (e.isTrusted) {
          browser.runtime.sendMessage({
            type: "autofill_remember_user",
            origin: location.origin,
            username: v
          }).catch(() => {});
        }
      }
    }
  }
  document.addEventListener("input", trackUserInput, true);
  document.addEventListener("change", trackUserInput, true);
  document.addEventListener("submit", e => {
    if (lastEditedPwVal || (e.isTrusted && e.target && Array.from(e.target.querySelectorAll?.('input[type="password"]') || []).some(el => el.value && isUsableInput(el)))) {
      maybeOfferSave(e.target, false);
    }
  }, true);
  document.addEventListener("click", e => {
    if (!e.isTrusted || !lastEditedPwVal) return;
    const btn = e.target?.closest?.('button, input[type="submit"], input[type="button"], [role="button"]');
    if (!btn) return;
    if (btn.type === "submit" || /(?:log\s*in|sign\s*in|sign\s*up|register|submit|continue|next|save|войти|вход|зарегистр|создать|продолж|далее|сохранить)/i.test(stepLabel(btn))) {
      const form = btn.form || (lastEditedPwEl && lastEditedPwEl.form) || null;
      setTimeout(() => maybeOfferSave(form, false), 40);
    }
  }, true);
  window.addEventListener("keydown", e => {
    if (e.isTrusted && e.key === "Enter" && lastEditedPwVal && e.target?.tagName === "INPUT" && e.target.type === "password") {
      setTimeout(() => maybeOfferSave(e.target.form || null, false), 40);
    }
  }, true);
  window.addEventListener("pagehide", () => {
    if (lastEditedPwVal) maybeOfferSave(null, true);
  });

  browser.runtime.onMessage.addListener((msg, sender) => {
    if (!msg || !sender || sender.id !== browser.runtime.id || sender.tab) return undefined;
    if (msg.type === "autofill_cancel" && msg.docKey === docKey) {
      endStep();
      return undefined;
    }
    if (msg.type === "autofill_scan") {
      reportFormState(true);
      return undefined;
    }
    if (msg.type === "autofill_apply") {
      if (window.top !== window) return Promise.resolve({ filled: false });
      if (typeof msg.isPrivate !== "boolean" || browser.extension.inIncognitoContext !== msg.isPrivate) {
        return Promise.resolve({ filled: false });
      }
      if (typeof msg.origin !== "string" || window.location.origin !== msg.origin) {
        return Promise.resolve({ filled: false });
      }
      return Promise.resolve(applyNow(msg));
    }
    return undefined;
  });

  // Ignore unrelated animations and feed updates on pages without login fields.
  const observer = new MutationObserver(changes => {
    if (!window.document || scanTimer !== null) return;
    if (changes.some(change => {
      if (change.target.tagName === "INPUT") return true;
      if (change.type === "childList") {
        if (lastStage !== "none") return true;
        for (const node of change.addedNodes) {
          if (node.nodeType === 1 && (node.tagName === "INPUT" || node.tagName === "FORM" || node.querySelector?.("input"))) {
            return true;
          }
        }
        return false;
      }
      if (change.type === "attributes") {
        if (change.attributeName === "class" || change.attributeName === "style") {
          return lastStage !== "none" && Boolean(change.target.matches?.("form,[role='dialog'],[hidden],[inert],[aria-hidden]"));
        }
        return Boolean(change.target.querySelector?.("input"));
      }
      return false;
    })) scheduleScan();
  });
  observer.observe(document, { childList:true, subtree:true, attributes:true,
    attributeFilter:["type","autocomplete","hidden","disabled","readonly","aria-hidden","inert"] });
  window.addEventListener("focusin", e => {
    if (e.target?.tagName === "INPUT") reportFormState(true);
  }, true);
  window.addEventListener("focusout", scheduleScan, true);
  window.addEventListener("pageshow", () => reportFormState(true));
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState !== "visible") endStep();
    else reportFormState(true);
  });
  reportFormState(true);
})();
