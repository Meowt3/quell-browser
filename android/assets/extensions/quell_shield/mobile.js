"use strict";

// Keep Gecko's own zoom for desktop layouts. Repair only elements that actually
// overflow a phone layout, without disabling pinch zoom or horizontal widgets.
(() => {
  if (window !== window.top || !/Android/i.test(navigator.userAgent) ||
      !(document instanceof HTMLDocument) || !document.body) return;
  const root = document.documentElement;
  const marker = "data-quell-fit";
  let width = 0, lastScrollWidth = 0, lastHref = location.href, queued = false, debounceTimer = null;
  let hasMarks = false;
  function clearMarks() {
    if (!hasMarks) return;
    hasMarks = false;
    for (const el of document.querySelectorAll("[data-quell-fit]")) el.removeAttribute(marker);
  }
  function fit() {
    queued = false;
    const viewport = root.clientWidth;
    if (location.href !== lastHref) {
      lastHref = location.href;
      clearMarks();
      lastScrollWidth = 0;
    }
    if (viewport !== width || document.fullscreenElement) {
      clearMarks();
      width = viewport;
      lastScrollWidth = 0;
    }
    const scrollW = root.scrollWidth;
    if (!viewport || viewport > screen.width * 1.15 || document.fullscreenElement ||
        scrollW <= viewport + 1 || (window.visualViewport?.scale || 1) > 1.01) {
      lastScrollWidth = scrollW;
      return;
    }
    lastScrollWidth = scrollW;

    // Follow only overflowing branches and batch writes after all layout reads.
    const fixes = [];
    const queue = [document.body];
    for (let i = 0; i < queue.length; i++) {
      const el = queue[i];
      if (!el || el.matches("dialog,nav,code,canvas,svg,form,input,select,textarea,button,[role=slider],[role=grid],[role=tablist],[role=listbox],[role=table],[role=region],[contenteditable]")) continue;
      const alreadyMarked = el.hasAttribute(marker);
      if (alreadyMarked) {
        if (el.getAttribute(marker) === "box") {
          for (let child = el.firstElementChild; child && queue.length < 1024; child = child.nextElementSibling) {
            queue.push(child);
          }
        }
        continue;
      }
      const rect = el.getBoundingClientRect();
      if (!rect.width || rect.right <= 0) continue;
      const wide = rect.width > viewport + 1 || rect.right > viewport + 1;
      if (!wide && el.scrollWidth <= el.clientWidth + 1) continue;
      const style = getComputedStyle(el);
      if (style.position === "fixed" || style.position === "absolute" || style.position === "sticky" ||
          (style.transform && style.transform !== "none")) continue;
      if (el.matches("img,video,iframe,embed") && wide) {
        if (el.matches("img,video") && (style.objectFit === "cover" || style.objectFit === "contain")) {
          fixes.push([el, "media-keep-height"]);
        } else {
          fixes.push([el, "media"]);
        }
      } else if (el.matches("pre,table")) {
        if (el.scrollWidth > viewport + 2 || wide) fixes.push([el, "scroll"]);
      } else if (!style.overflowX || style.overflowX === "visible") {
        if (wide && el.matches("body,main,article,section,div,figure,header,footer")) {
          fixes.push([el, "box"]);
        } else if (el.matches("p,li,h1,h2,h3,h4,blockquote") && style.whiteSpace !== "nowrap") {
          fixes.push([el, "wrap"]);
        }
        for (let child = el.firstElementChild; child && queue.length < 1024; child = child.nextElementSibling) {
          queue.push(child);
        }
      }
    }
    if (fixes.length) hasMarks = true;
    for (const [el, mode] of fixes) el.setAttribute(marker, mode);
    // Small paint overhangs from rounding or viewport-sized decoration can
    // still pan the whole page. Leave larger, meaningful scroll ranges intact.
    if (!fixes.length && scrollW - viewport <= 16 && getComputedStyle(root).overflowX === "visible") {
      hasMarks = true;
      root.setAttribute(marker, "edge");
    }
  }
  function schedule() {
    if (queued || document.hidden) return;
    queued = true;
    requestAnimationFrame(fit);
  }
  function scheduleDebounced() {
    if (document.hidden || debounceTimer !== null) return;
    debounceTimer = setTimeout(() => {
      debounceTimer = null;
      if (root.clientWidth !== width || root.scrollWidth !== lastScrollWidth || location.href !== lastHref) {
        schedule();
      }
    }, 180);
  }
  new ResizeObserver(scheduleDebounced).observe(document.body);
  window.addEventListener("resize", schedule);
  window.addEventListener("pageshow", schedule);
  window.addEventListener("popstate", () => { clearMarks(); lastScrollWidth = 0; schedule(); });
  window.addEventListener("hashchange", () => { clearMarks(); lastScrollWidth = 0; schedule(); });
  document.addEventListener("visibilitychange", schedule);
  document.addEventListener("fullscreenchange", () => { clearMarks(); lastScrollWidth = 0; schedule(); });
  document.addEventListener("load", e => {
    if (e.target?.matches?.("img,iframe,video")) scheduleDebounced();
  }, true);
  schedule();
})();
