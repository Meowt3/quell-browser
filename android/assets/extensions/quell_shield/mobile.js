"use strict";

// Keep Gecko's own zoom for desktop layouts. Repair only elements that actually
// overflow a phone layout, without disabling pinch zoom or horizontal widgets.
(() => {
  if (window !== window.top || !/Android/i.test(navigator.userAgent) ||
      !(document instanceof HTMLDocument) || !document.body) return;
  const root = document.documentElement;
  const marker = "data-quell-fit";
  let width = 0, queued = false;
  function fit() {
    queued = false;
    const viewport = root.clientWidth;
    if (viewport !== width) {
      for (const el of document.querySelectorAll("[data-quell-fit]")) el.removeAttribute(marker);
      width = viewport;
    }
    if (!viewport || viewport > screen.width * 1.15 || document.fullscreenElement ||
        root.scrollWidth <= viewport + 1 || (window.visualViewport?.scale || 1) > 1.01) return;

    // Follow only overflowing branches and batch writes after all layout reads.
    const fixes = [];
    const queue = [document.body];
    for (let i = 0; i < queue.length; i++) {
      const el = queue[i];
      if (!el || el.hasAttribute(marker) || el.matches("dialog,nav,[role=slider],[role=grid],[contenteditable]")) continue;
      const rect = el.getBoundingClientRect();
      if (!rect.width || rect.left >= viewport || rect.right <= 0) continue;
      const wide = rect.width > viewport + 1;
      if (!wide && el.scrollWidth <= el.clientWidth + 1) continue;
      const style = getComputedStyle(el);
      if (style.position === "fixed" || style.position === "absolute" ||
          (style.transform && style.transform !== "none")) continue;
      if (el.matches("img,video,iframe,embed") && wide) {
        fixes.push([el, "media"]);
      } else if (el.matches("pre,table")) {
        fixes.push([el, "scroll"]);
      } else if (!style.overflowX || style.overflowX === "visible") {
        if (wide && el.matches("body,main,article,section,div,figure,header,footer")) {
          fixes.push([el, "box"]);
        } else if (el.matches("p,li,h1,h2,h3,h4,blockquote,a") && style.whiteSpace !== "nowrap") {
          fixes.push([el, "wrap"]);
        }
        for (let child = el.firstElementChild; child && queue.length < 384; child = child.nextElementSibling) {
          queue.push(child);
        }
      }
    }
    for (const [el, mode] of fixes) el.setAttribute(marker, mode);
    // Small paint overhangs from rounding or viewport-sized decoration can
    // still pan the whole page. Leave larger, meaningful scroll ranges intact.
    if (!fixes.length && root.scrollWidth - viewport <= 16 && getComputedStyle(root).overflowX === "visible") {
      root.setAttribute(marker, "edge");
    }
  }
  function schedule() {
    if (queued || document.hidden) return;
    queued = true;
    requestAnimationFrame(fit);
  }
  new ResizeObserver(schedule).observe(document.body);
  window.addEventListener("resize", schedule);
  window.addEventListener("pageshow", schedule);
  document.addEventListener("visibilitychange", schedule);
  document.addEventListener("fullscreenchange", schedule);
  document.addEventListener("load", e => {
    if (e.target?.matches?.("img,iframe,video")) schedule();
  }, true);
  schedule();
})();
