"use strict";

const scriptRegistrations = new Map();
const activeXhrControllers = new Map();
const MAX_SCRIPT_XHR = 2;
const MAX_GLOBAL_XHR = 4;
const MAX_SCRIPT_QUEUE = 16;
const MAX_XHR_RESPONSE_BYTES = 8 * 1024 * 1024;
const MAX_NON_XHR_PAYLOAD_CHARS = 1024 * 1024;
const BLOCKED_CONNECT_SUFFIXES = [".localhost", ".local", ".lan", ".internal", ".home.arpa", ".test", ".invalid"];
const FORBIDDEN_STORE_KEYS = new Set(["__proto__", "constructor", "prototype"]);
let activeGlobalXhr = 0;

function isBlockedConnectHost(hostname) {
  const h = hostname.toLowerCase().replace(/\.+$/, "");
  if (!h || h === "localhost" || h.includes(":")) return true;
  if (/^\d{1,3}(?:\.\d{1,3}){3}$/.test(h)) return true;
  return BLOCKED_CONNECT_SUFFIXES.some(sfx => h.endsWith(sfx));
}

function connectHostAllowed(hostname, connectList, selfHost = null) {
  const h = hostname.toLowerCase().replace(/\.+$/, "");
  if (isBlockedConnectHost(h)) return false;
  const selfNorm = typeof selfHost === "string" ? selfHost.toLowerCase().replace(/\.+$/, "") : "";
  return (connectList || []).some(raw => {
    const domain = String(raw || "").toLowerCase().replace(/\.+$/, "");
    if (!domain) return false;
    if (domain === "self") {
      return Boolean(selfNorm) && !isBlockedConnectHost(selfNorm) && h === selfNorm;
    }
    if (domain.startsWith("*.")) {
      const base = domain.slice(2);
      if (!base || base.includes("*")) return false;
      return h.endsWith("." + base) && h.length > base.length + 1;
    }
    return h === domain;
  });
}

function utf8ByteLength(str) {
  let n = 0;
  for (let i = 0; i < str.length; i++) {
    const c = str.charCodeAt(i);
    if (c < 0x80) n += 1;
    else if (c < 0x800) n += 2;
    else if (c >= 0xd800 && c <= 0xdbff) { n += 4; i++; }
    else n += 3;
  }
  return n;
}

function decodeScriptBytes(b64) {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function encodeScriptBytes(bytes) {
  const chunks = [];
  for (let i = 0; i < bytes.length; i += 16384) chunks.push(String.fromCharCode(...bytes.subarray(i, i + 16384)));
  return btoa(chunks.join(""));
}

function concatChunks(parts, totalSize) {
  if (parts.length === 1) return parts[0];
  const out = new Uint8Array(totalSize);
  let offset = 0;
  for (let i = 0; i < parts.length; i++) {
    out.set(parts[i], offset);
    offset += parts[i].byteLength;
  }
  return out;
}

function abortTabXhrs(tabId) {
  const prefix = ":" + String(tabId) + ":";
  for (const [key, state] of activeXhrControllers.entries()) {
    if (key.includes(prefix)) {
      state.abortedByUser = true;
      try { state.controller.abort(); } catch (_) {}
    }
  }
}

if (typeof browser !== "undefined" && browser.tabs && browser.tabs.onRemoved) {
  browser.tabs.onRemoved.addListener(tabId => abortTabXhrs(tabId));
}

async function scriptRequest(script, request, callerKey = "0:0", selfHost = null, rawBytes = false) {
  const allowed = (...names) => names.some(name => script.grants.includes(name));
  if (request.op === "xhr_abort") {
    const key = script.id + ":" + callerKey + ":" + String(request.reqId || "");
    const ctrl = activeXhrControllers.get(key);
    if (ctrl) {
      ctrl.abortedByUser = true;
      ctrl.controller.abort();
    }
    return { aborted: Boolean(ctrl) };
  }
  if (request.op === "xhr") {
    if (!allowed("GM_xmlhttpRequest", "GM.xmlHttpRequest", "GM.xmlhttpRequest")) throw Error("grant");
    const url = new URL(request.url);
    if (url.protocol !== "https:" || url.port || url.username || url.password ||
        !connectHostAllowed(url.hostname, script.connect, selfHost)) throw Error("domain");
    const method = String(request.method || "GET").toUpperCase();
    if (!["GET", "HEAD", "POST", "PUT", "DELETE", "PATCH"].includes(method)) throw Error("method");
    script.activeXhr = script.activeXhr || 0;
    if (script.activeXhr >= MAX_SCRIPT_XHR || activeGlobalXhr >= MAX_GLOBAL_XHR) {
      throw Error("Too many concurrent requests");
    }
    const headers = new Headers();
    const denied = /^(?:cookie|host|origin|referer|user-agent|te|transfer-encoding|upgrade|accept-encoding|forwarded|proxy-.*|sec-.*|connection|content-length|set-cookie|x-http-method-override|x-original-url|x-rewrite-url|x-forwarded-.*)$/i;
    for (const [name, value] of Object.entries(request.headers || {})) {
      if (value == null) continue;
      if (!denied.test(name)) headers.set(name, String(value));
    }
    const controller = new AbortController();
    const reqKey = request.reqId ? script.id + ":" + callerKey + ":" + String(request.reqId) : null;
    if (reqKey && activeXhrControllers.has(reqKey)) throw Error("duplicate request");
    const state = { owner: script, controller, timedOut: false, abortedByUser: false };
    if (reqKey) activeXhrControllers.set(reqKey, state);
    script.activeXhr += 1;
    activeGlobalXhr += 1;
    const timeoutMs = Math.min(90000, Math.max(1000, +request.timeout || 30000));
    const timeout = setTimeout(() => { state.timedOut = true; controller.abort(); }, timeoutMs);
    try {
      const noBody = method === "GET" || method === "HEAD" || request.data == null;
      const body = noBody ? undefined : (request.binary ? decodeScriptBytes(request.data) : request.data);
      const response = await fetch(url.href, {
        method, headers, body, credentials: "omit",
        redirect: "error", referrerPolicy: "no-referrer", signal: controller.signal
      });
      const reader = response.body?.getReader();
      const parts = [];
      let size = 0;
      while (reader) {
        const { done, value } = await reader.read();
        if (done) break;
        size += value.byteLength;
        if (size > MAX_XHR_RESPONSE_BYTES) {
          controller.abort();
          throw Error("response size");
        }
        parts.push(value);
      }
      return {
        status: response.status, statusText: response.statusText, finalUrl: response.url || url.href,
        responseHeaders: Array.from(response.headers, pair => pair.join(": ")).join("\r\n"),
        mime: response.headers.get("content-type"),
        body: rawBytes ? concatChunks(parts, size) : new Blob(parts)
      };
    } catch (err) {
      if (state.timedOut) return { timedOut: true, finalUrl: url.href };
      if (state.abortedByUser) return { aborted: true, finalUrl: url.href };
      throw err;
    } finally {
      clearTimeout(timeout);
      if (reqKey && activeXhrControllers.get(reqKey) === state) activeXhrControllers.delete(reqKey);
      script.activeXhr = Math.max(0, script.activeXhr - 1);
      activeGlobalXhr = Math.max(0, activeGlobalXhr - 1);
    }
  }
  const store = "quell.script." + script.id;
  const reading = request.op === "read";
  if (reading && !allowed("GM_getValue", "GM.getValue", "GM_getValues", "GM.getValues", "GM_listValues", "GM.listValues")) throw Error("grant");
  if (request.op === "set" && !allowed("GM_setValue", "GM.setValue", "GM_setValues", "GM.setValues")) throw Error("grant");
  if (request.op === "set_many" && !allowed("GM_setValues", "GM.setValues")) throw Error("grant");
  if (request.op === "delete" && !allowed("GM_deleteValue", "GM.deleteValue", "GM_deleteValues", "GM.deleteValues")) throw Error("grant");
  if (request.op === "delete_many" && !allowed("GM_deleteValues", "GM.deleteValues")) throw Error("grant");
  if (!["read", "set", "set_many", "delete", "delete_many"].includes(request.op)) throw Error("operation");
  const values = Object.assign(Object.create(null), (await browser.storage.local.get(store))[store]);
  if (reading) return values;
  if (request.op === "set_many") {
    if (!request.entries || typeof request.entries !== "object" || Array.isArray(request.entries)) throw Error("entries");
    for (const [k, v] of Object.entries(request.entries)) {
      if (typeof k !== "string" || k.length > 512 || FORBIDDEN_STORE_KEYS.has(k)) throw Error("key");
      if (v === undefined) delete values[k];
      else values[k] = v;
    }
  } else if (request.op === "delete_many") {
    if (!Array.isArray(request.keys)) throw Error("keys");
    for (const k of request.keys) {
      if (typeof k !== "string" || k.length > 512 || FORBIDDEN_STORE_KEYS.has(k)) throw Error("key");
      delete values[k];
    }
  } else {
    if (typeof request.key !== "string" || request.key.length > 512 || FORBIDDEN_STORE_KEYS.has(request.key)) {
      throw Error("key");
    }
    if (request.op === "delete" || request.value === undefined) delete values[request.key];
    else values[request.key] = request.value;
  }
  if (utf8ByteLength(JSON.stringify(values)) > 512 * 1024) throw Error("storage size");
  await browser.storage.local.set({ [store]: values });
  return true;
}

async function handleScriptCall(msg, sender) {
  const script = scriptRegistrations.get(msg.id);
  if (!script || !script.token || script.token !== msg.token || sender.tab?.incognito !== false ||
      sender.id !== browser.runtime.id || typeof msg.payload !== "string") throw Error("unauthorized");
  const request = JSON.parse(msg.payload);
  if (!Number.isInteger(sender.tab.id) || typeof msg.instance !== "string" || !msg.instance) throw Error("caller");
  const callerKey = sender.tab.id + ":" + (sender.frameId ?? 0) + ":" + msg.instance;
  let selfHost = null;
  try {
    const rawOrigin = sender.url || sender.tab?.url;
    if (typeof rawOrigin === "string") {
      const parsed = new URL(rawOrigin);
      if (parsed.protocol === "https:") selfHost = parsed.hostname;
    }
  } catch (_) {}
  if (request.op === "xhr_abort") {
    if (msg.payload.length > MAX_NON_XHR_PAYLOAD_CHARS) throw Error("payload size");
    return JSON.stringify(await scriptRequest(script, request, callerKey, selfHost));
  }
  if (request.op !== "xhr") {
    if (msg.payload.length > MAX_NON_XHR_PAYLOAD_CHARS) throw Error("payload size");
    script.queueDepth = script.queueDepth || 0;
    if (script.queueDepth >= MAX_SCRIPT_QUEUE) throw Error("queue full");
    script.queueDepth += 1;
    const job = script.queue.catch(() => {}).then(() => scriptRequest(script, request, callerKey, selfHost));
    script.queue = job.then(() => {}, () => {}).finally(() => { script.queueDepth = Math.max(0, script.queueDepth - 1); });
    return JSON.stringify(await job);
  }
  const result = await scriptRequest(script, request, callerKey, selfHost, true);
  if (result.timedOut || result.aborted) return JSON.stringify(result);
  const bytes = result.body instanceof Uint8Array
    ? result.body
    : new Uint8Array(await result.body.arrayBuffer());
  result.body = encodeScriptBytes(bytes);
  return JSON.stringify(result);
}

// Runs inside the user-script realm. Retry only failed anonymous, detached
// Audio elements using ordinary CORS fetch, never the privileged GM transport.
function sandboxAudio(NativeAudio) {
  if (!NativeAudio) return NativeAudio;
  const maxBytes = 8 * 1024 * 1024;
  return new Proxy(NativeAudio, {
    construct(target, args, ctor) {
      const audio = Reflect.construct(target, args, ctor);
      if (!args.length || !audio.src.startsWith("https://")) return audio;
      const src = audio.src;
      audio.addEventListener("error", async () => {
        if (audio.error?.code !== 4 || audio.isConnected || audio.src !== src ||
            audio.crossOrigin !== "anonymous") return;
        const url = new URL(src);
        if (url.username || url.password || url.port) return;
        const startedAt = performance.now();
        const initialTime = audio.currentTime;
        const wasPlaying = !audio.paused;
        const controller = new AbortController();
        const abort = () => controller.abort();
        const timeout = setTimeout(abort, 15000);
        audio.addEventListener("emptied", abort, {once:true});
        try {
          const res = await fetch(src, {mode:"cors", credentials:"omit", redirect:"error",
            referrerPolicy:"no-referrer", signal:controller.signal});
          const type = res.headers.get("content-type")?.split(";")[0].trim();
          if (!res.ok || !type?.startsWith("audio/") || !res.body ||
              Number(res.headers.get("content-length")) > maxBytes) return;
          const reader = res.body.getReader(), chunks = [];
          let size = 0;
          while (true) {
            const {done, value} = await reader.read();
            if (done) break;
            size += value.byteLength;
            if (size > maxBytes) return;
            chunks.push(value);
          }
          if (!size || controller.signal.aborted || audio.src !== src || audio.isConnected ||
              audio.crossOrigin !== "anonymous") return;
          const position = audio.currentTime, playing = !audio.paused;
          const local = URL.createObjectURL(new Blob(chunks, {type}));
          let cleanup;
          const release = () => {
            clearTimeout(cleanup);
            URL.revokeObjectURL(local);
            audio.removeEventListener("loadeddata", release);
            audio.removeEventListener("error", release);
          };
          cleanup = setTimeout(release, 30000);
          audio.addEventListener("loadeddata", release);
          audio.addEventListener("error", release);
          audio.src = local;
          // A stopped media clock must catch up while its video keeps playing.
          // Respect any explicit seek or pause made during the fetch.
          const stalled = wasPlaying && playing && initialTime === position && position > 0;
          audio.currentTime = position + (stalled ? (performance.now() - startedAt) * audio.playbackRate / 1000 : 0);
          if (playing) await audio.play();
        } catch (_) {
          // Keep the original media failure if CORS, decoding or playback fails.
        } finally {
          clearTimeout(timeout);
          audio.removeEventListener("emptied", abort);
          controller.abort();
        }
      }, {once:true});
      return audio;
    }
  });
}

// Serialized as source by the trusted background. Runs only in the user-script sandbox.
function installScriptGlobals(info, encodeBytes, decodeBytes) {
  const grants = info.script.grant || info.script.grants || [];
  const GM = { info };
  globalThis.GM = GM;
  globalThis.GM_info = info;
  function expose(legacy, modern, fn) {
    if (grants.includes("GM_" + legacy)) globalThis["GM_" + legacy] = fn;
    if (grants.includes("GM." + modern)) GM[modern] = async (...args) => fn(...args);
  }
  expose("addStyle", "addStyle", css => {
    const node = document.createElement("style");
    node.textContent = css;
    const target = document.head || document.documentElement;
    if (target) target.appendChild(node);
    else document.addEventListener("DOMContentLoaded", () => (document.head || document.documentElement)?.appendChild(node), { once: true });
    return node;
  });
  expose("addElement", "addElement", (parentOrTag, tagOrAttrs, maybeAttrs) => {
    const hasParent = parentOrTag && typeof parentOrTag === "object" && typeof parentOrTag.appendChild === "function";
    const parent = hasParent ? parentOrTag : (document.head || document.documentElement || document.body);
    const tag = String(hasParent ? tagOrAttrs : parentOrTag);
    const attrs = (hasParent ? maybeAttrs : tagOrAttrs) || {};
    const node = document.createElement(tag);
    if (attrs && typeof attrs === "object") {
      for (const [k, v] of Object.entries(attrs)) {
        if (v == null) continue;
        if (k === "textContent") node.textContent = String(v);
        else node.setAttribute(k, String(v));
      }
    }
    if (parent) parent.appendChild(node);
    else document.addEventListener("DOMContentLoaded", () => (document.head || document.documentElement)?.appendChild(node), { once: true });
    return node;
  });
  expose("log", "log", (...args) => console.log(...args));
  const menuCommands = new Map();
  let menuSeq = 0;
  expose("registerMenuCommand", "registerMenuCommand", (caption, fn) => {
    const id = ++menuSeq;
    menuCommands.set(id, { caption: String(caption ?? ""), fn });
    return id;
  });
  expose("unregisterMenuCommand", "unregisterMenuCommand", id => {
    menuCommands.delete(id);
  });
  expose("setClipboard", "setClipboard", data => {
    const text = String(data ?? "");
    if (typeof navigator !== "undefined" && navigator.clipboard?.writeText) {
      return navigator.clipboard.writeText(text).catch(() => {});
    }
    return undefined;
  });
  expose("openInTab", "openInTab", url => {
    const resolved = new URL(String(url), typeof location !== "undefined" ? location.href : "https://invalid/");
    if (resolved.protocol !== "https:" && resolved.protocol !== "http:") throw Error("url");
    const win = typeof window !== "undefined" && typeof window.open === "function"
      ? window.open(resolved.href, "_blank", "noopener,noreferrer")
      : null;
    return {
      get closed() { return win ? Boolean(win.closed) : true; },
      close() { try { win?.close?.(); } catch (_) {} }
    };
  });
  if (grants.includes("window.onurlchange") && typeof window !== "undefined" && typeof location !== "undefined") {
    try {
      if (window.onurlchange === undefined) window.onurlchange = null;
      let lastHref = location.href;
      const emitUrlChange = () => {
        const next = location.href;
        if (next === lastHref) return;
        lastHref = next;
        const payload = { url: next };
        try {
          if (typeof window.onurlchange === "function") window.onurlchange(payload);
        } catch (_) {}
        try {
          if (typeof window.dispatchEvent === "function" && typeof CustomEvent === "function") {
            window.dispatchEvent(new CustomEvent("urlchange", { detail: payload }));
          }
        } catch (_) {}
      };
      if (typeof window.addEventListener === "function") {
        window.addEventListener("popstate", emitUrlChange);
        window.addEventListener("hashchange", emitUrlChange);
      }
    } catch (_) {}
  }
  expose("notification", "notification", options => {
    const obj = options && typeof options === "object" ? options : null;
    const title = obj?.title ? String(obj.title).slice(0, 80) + ": " : "";
    const text = String(obj?.text ?? options ?? "").slice(0, 300);
    const timeout = Math.min(15000, Math.max(1000, Number(obj?.timeout) || 4000));
    const show = () => {
      const root = document.documentElement;
      if (!root) return;
      const node = document.createElement("div");
      node.textContent = title + text;
      node.style.cssText = "position:fixed;bottom:16px;left:16px;right:16px;padding:12px;background:#222;color:white;z-index:2147483647;pointer-events:none;border-radius:10px";
      root.appendChild(node);
      setTimeout(() => {
        node.remove();
        try { obj?.ondone?.(); } catch (_) {}
      }, timeout);
    };
    if (document.documentElement) show();
    else document.addEventListener("DOMContentLoaded", show, { once: true });
  });
  const call = async request => JSON.parse(await quellScriptCall(JSON.stringify(request)));
  const values = Object.create(null);
  const keySeq = Object.create(null);
  const get = (key, fallback) => Object.hasOwn(values, key) ? values[key] : fallback;
  expose("getValue", "getValue", get);
  expose("listValues", "listValues", () => Object.keys(values));
  function pickValues(storeObj, defaults) {
    const isMap = defaults && typeof defaults === "object" && !Array.isArray(defaults);
    const keys = Array.isArray(defaults) ? defaults : Object.keys(isMap ? defaults : storeObj);
    const out = {};
    for (const key of keys) {
      out[key] = Object.hasOwn(storeObj, key) ? storeObj[key] : (isMap && Object.hasOwn(defaults, key) ? defaults[key] : undefined);
    }
    return out;
  }
  async function refreshValues() {
    const seqSnap = Object.assign(Object.create(null), keySeq);
    const fresh = Object.assign(Object.create(null), await call({ op: "read" }));
    for (const k of Object.keys(values)) {
      if ((keySeq[k] || 0) === (seqSnap[k] || 0) && !Object.hasOwn(fresh, k)) {
        delete values[k];
      }
    }
    for (const k of Object.keys(fresh)) {
      if ((keySeq[k] || 0) === (seqSnap[k] || 0)) {
        values[k] = fresh[k];
      }
    }
  }
  if (grants.includes("GM_getValues")) globalThis.GM_getValues = defaults => pickValues(values, defaults);
  if (grants.includes("GM.getValues")) GM.getValues = async defaults => {
    await refreshValues();
    return pickValues(values, defaults);
  };
  if (grants.includes("GM.getValue")) GM.getValue = async (key, fallback) => {
    await refreshValues();
    return get(key, fallback);
  };
  if (grants.includes("GM.listValues")) GM.listValues = async () => {
    await refreshValues();
    return Object.keys(values);
  };
  const valueListeners = new Map();
  let listenerSeq = 0;
  function notifyValueListeners(key, oldVal, newVal) {
    if (oldVal === newVal) return;
    for (const entry of valueListeners.values()) {
      if (entry.key === key) {
        try { entry.fn(key, oldVal, newVal, false); } catch (_) {}
      }
    }
  }
  expose("addValueChangeListener", "addValueChangeListener", (key, fn) => {
    if (typeof fn !== "function") return 0;
    const id = ++listenerSeq;
    valueListeners.set(id, { key: String(key), fn });
    return id;
  });
  expose("removeValueChangeListener", "removeValueChangeListener", id => {
    valueListeners.delete(id);
  });
  expose("setValue", "setValue", (key, value) => {
    if (key === "__proto__" || key === "constructor" || key === "prototype") return Promise.reject(Error("key"));
    const hadPrev = Object.hasOwn(values, key);
    const prev = values[key];
    const seq = (keySeq[key] || 0) + 1;
    keySeq[key] = seq;
    if (value === undefined) delete values[key];
    else values[key] = value;
    notifyValueListeners(key, prev, value);
    return call({ op: "set", key, value }).catch(err => {
      if (keySeq[key] === seq) {
        if (hadPrev) values[key] = prev;
        else delete values[key];
      }
      throw err;
    });
  });
  expose("setValues", "setValues", map => {
    if (!map || typeof map !== "object" || Array.isArray(map)) return Promise.reject(Error("entries"));
    const entries = Object.create(null);
    const rollback = [];
    for (const [k, v] of Object.entries(map)) {
      if (k === "__proto__" || k === "constructor" || k === "prototype") return Promise.reject(Error("key"));
      entries[k] = v;
    }
    for (const [k, v] of Object.entries(entries)) {
      const hadPrev = Object.hasOwn(values, k);
      const prev = values[k];
      const seq = (keySeq[k] || 0) + 1;
      keySeq[k] = seq;
      rollback.push([k, hadPrev, prev, seq]);
      if (v === undefined) delete values[k];
      else values[k] = v;
      notifyValueListeners(k, prev, v);
    }
    return call({ op: "set_many", entries }).catch(err => {
      for (const [k, hadPrev, prev, seq] of rollback) {
        if (keySeq[k] === seq) {
          if (hadPrev) values[k] = prev;
          else delete values[k];
        }
      }
      throw err;
    });
  });
  expose("deleteValue", "deleteValue", key => {
    if (key === "__proto__" || key === "constructor" || key === "prototype") return Promise.reject(Error("key"));
    const hadPrev = Object.hasOwn(values, key);
    const prev = values[key];
    const seq = (keySeq[key] || 0) + 1;
    keySeq[key] = seq;
    delete values[key];
    if (hadPrev) notifyValueListeners(key, prev, undefined);
    return call({ op: "delete", key }).catch(err => {
      if (keySeq[key] === seq && hadPrev) values[key] = prev;
      throw err;
    });
  });
  expose("deleteValues", "deleteValues", keys => {
    if (!Array.isArray(keys)) return Promise.reject(Error("keys"));
    const clean = [];
    for (const k of keys) {
      if (typeof k !== "string" || k === "__proto__" || k === "constructor" || k === "prototype") return Promise.reject(Error("key"));
      clean.push(k);
    }
    const rollback = [];
    for (const k of clean) {
      const hadPrev = Object.hasOwn(values, k);
      const prev = values[k];
      const seq = (keySeq[k] || 0) + 1;
      keySeq[k] = seq;
      rollback.push([k, hadPrev, prev, seq]);
      delete values[k];
      if (hadPrev) notifyValueListeners(k, prev, undefined);
    }
    return call({ op: "delete_many", keys: clean }).catch(err => {
      for (const [k, hadPrev, prev, seq] of rollback) {
        if (keySeq[k] === seq && hadPrev) values[k] = prev;
      }
      throw err;
    });
  });
  let reqCounter = 0;
  function invokeSafe(fn, arg) {
    if (typeof fn !== "function") return;
    try { fn(arg); } catch (_) {}
  }
  function xhr(opts) {
    let cancelled = false;
    let reader = null;
    let settled = false;
    const reqId = ++reqCounter;
    const run = async () => {
      const resolvedUrl = new URL(String(opts.url), location.href).href;
      let { data } = opts;
      let hdrs = {};
      if (typeof Headers !== "undefined" && opts.headers instanceof Headers) {
        opts.headers.forEach((v, k) => { hdrs[k] = v; });
      } else if (opts.headers && typeof opts.headers === "object") {
        for (const [k, v] of Object.entries(opts.headers)) {
          if (v != null) hdrs[k] = String(v);
        }
      }
      if (typeof FormData !== "undefined" && data instanceof FormData) {
        throw Error("FormData is not supported in sandboxed GM_xmlhttpRequest");
      }
      if (typeof URLSearchParams !== "undefined" && data instanceof URLSearchParams) {
        data = data.toString();
        if (!Object.keys(hdrs).some(k => k.toLowerCase() === "content-type")) {
          hdrs["Content-Type"] = "application/x-www-form-urlencoded;charset=UTF-8";
        }
      }
      // Gecko may resolve Blob.arrayBuffer() in a different realm. Its buffer
      // fails instanceof ArrayBuffer in the userScripts sandbox.
      const wasBlob = data instanceof Blob;
      let encodedBlob = false;
      if (wasBlob) {
        if (data.size > 4 * 1024 * 1024) throw Error("request size");
        if (data.type && !Object.keys(hdrs).some(k => k.toLowerCase() === "content-type")) {
          hdrs["Content-Type"] = data.type;
        }
        // FileReader transfers a string across Gecko compartments. Do not
        // access a foreign buffer's constructor or waive Xray protections.
        if (typeof FileReader !== "undefined") {
          data = await new Promise((resolve, reject) => {
            reader = new FileReader();
            reader.onload = () => resolve(reader.result.slice(reader.result.indexOf(",") + 1));
            reader.onerror = () => reject(Error("blob read"));
            reader.onabort = () => resolve("");
            reader.readAsDataURL(data);
          });
          reader = null;
          encodedBlob = true;
        } else {
          data = await data.arrayBuffer();
        }
      }
      if (cancelled) return { aborted: true, readyState: 4, status: 0, statusText: "", finalUrl: resolvedUrl, responseHeaders: "", context: opts.context };
      if (wasBlob && !encodedBlob) data = new Uint8Array(data);
      else if (data && typeof data === "object" && !ArrayBuffer.isView(data)) {
        // Brand check through the intrinsic getter, independent of the realm.
        Object.getOwnPropertyDescriptor(ArrayBuffer.prototype, "byteLength").get.call(data);
        data = new Uint8Array(data);
      }
      const binary = encodedBlob || ArrayBuffer.isView(data);
      if (binary && !encodedBlob) {
        if (data.byteLength > 4 * 1024 * 1024) throw Error("request size");
        data = encodeBytes(new Uint8Array(data.buffer, data.byteOffset, data.byteLength));
      }
      else if (data != null) data = String(data);
      const res = await call({
        op: "xhr", reqId, url: resolvedUrl, method: opts.method,
        headers: hdrs, data, binary, timeout: opts.timeout
      });
      if (cancelled || res.aborted) return { aborted: true, readyState: 4, status: 0, statusText: "", finalUrl: res.finalUrl || resolvedUrl, responseHeaders: "", context: opts.context };
      if (res.timedOut) return { timedOut: true, readyState: 4, status: 0, statusText: "", finalUrl: res.finalUrl || resolvedUrl, responseHeaders: "", context: opts.context };
      const bytes = decodeBytes(res.body);
      delete res.body;
      res.readyState = 4;
      res.context = opts.context;
      if (opts.responseType === "blob") res.response = new Blob([bytes], { type: res.mime || "" });
      else if (opts.responseType === "arraybuffer") res.response = bytes.buffer;
      else {
        res.responseText = new TextDecoder().decode(bytes);
        if (opts.responseType === "json") {
          try { res.response = JSON.parse(res.responseText); } catch (_) { res.response = null; }
        } else if (opts.responseType === "document" && typeof DOMParser === "function") {
          const mime = (opts.overrideMimeType || res.mime || "text/html").split(";")[0].trim();
          const docType = ["text/html", "text/xml", "application/xml", "application/xhtml+xml", "image/svg+xml"].includes(mime) ? mime : "text/html";
          try { res.response = new DOMParser().parseFromString(res.responseText, docType); } catch (_) { res.response = null; }
        } else {
          res.response = res.responseText;
        }
      }
      return res;
    };
    const promise = run();
    promise.then(result => {
      if (settled) return;
      settled = true;
      if (result.aborted || cancelled) return;
      invokeSafe(opts.onreadystatechange, result);
      if (result.timedOut) invokeSafe(opts.ontimeout, result);
      else invokeSafe(opts.onload, result);
      invokeSafe(opts.onloadend, result);
    }, err => {
      if (settled || cancelled) return;
      settled = true;
      const errRes = { readyState: 4, status: 0, statusText: "", responseHeaders: "", error: String(err), context: opts.context };
      invokeSafe(opts.onreadystatechange, errRes);
      invokeSafe(opts.onerror, errRes);
      invokeSafe(opts.onloadend, errRes);
    });
    promise.abort = () => {
      if (cancelled || settled) return;
      cancelled = true;
      settled = true;
      if (reader) reader.abort();
      else call({ op: "xhr_abort", reqId }).catch(() => {});
      const abortRes = { readyState: 4, status: 0, statusText: "", responseHeaders: "", context: opts.context };
      invokeSafe(opts.onabort, abortRes);
      invokeSafe(opts.onloadend, abortRes);
    };
    return promise;
  }
  if (grants.includes("GM_xmlhttpRequest")) globalThis.GM_xmlhttpRequest = xhr;
  if (grants.includes("GM.xmlHttpRequest") || grants.includes("GM.xmlhttpRequest")) GM.xmlHttpRequest = GM.xmlhttpRequest = xhr;
  if (grants.some(g => /^GM[._](?:getValues?|listValues)$/.test(g))) {
    return call({ op: "read" }).then(stored => Object.assign(values, stored));
  }
}

// Gecko selects matching documents. No page listener or polling is installed.
const applyUserScripts = (() => {
  let pending = Promise.resolve();
  function options(s, token) {
    const info = JSON.stringify({
      scriptHandler: "Quell",
      script: {
        name: s.name, namespace: s.namespace, version: s.version,
        matches: s.matches, excludes: s.excludeGlobs, excludeMatches: s.excludeMatches,
        "run-at": s.runAt, grant: s.grants, grants: s.grants
      }
    });
    const init = "(" + installScriptGlobals.toString() + ")(" + info + "," +
      encodeScriptBytes.toString() + "," + decodeScriptBytes.toString() + ")";
    const media = s.code.includes("Audio") ? "const Audio=(" + sandboxAudio.toString() + ")(globalThis.Audio);" : "";
    const code = "(function(){const ready=" + init + ";" + media + "const run=function(){\n" + s.code +
      "\n}; if(ready) ready.catch(()=>{}).then(()=>run.call(window)); else run.call(window);})();";
    return {
      matches: s.matches, excludeGlobs: s.excludeGlobs, scriptMetadata: { id: s.id, token },
      excludeMatches: [...s.excludeMatches, "https://addons.mozilla.org/*",
        "https://accounts.firefox.com/*", "https://oauth.accounts.firefox.com/*",
        "https://chromewebstore.google.com/*", "https://chrome.google.com/webstore/*"],
      cookieStoreId: "firefox-default", allFrames: s.allFrames, runAt: s.runAt, js: [{ code }]
    };
  }
  async function sync(items, changedId, erase) {
    // A reconnect sends a full snapshot. A toggle sends at most one enabled script.
    if (changedId != null && (!Number.isSafeInteger(changedId) || changedId <= 0 ||
        items.length > 1 || items.some(s => s.id !== changedId))) return [changedId];
    const wanted = new Map(items.map(s => [s.id, s.revision]));
    const failed = [];
    for (const [id, entry] of scriptRegistrations) {
      if (changedId != null && changedId !== id) continue;
      if (entry.token && wanted.get(id) === entry.revision) continue;
      entry.token = null;
      for (const state of activeXhrControllers.values()) {
        if (state.owner === entry) {
          state.abortedByUser = true;
          state.controller.abort();
        }
      }
      try {
        await entry.registration.unregister();
        scriptRegistrations.delete(id);
      } catch (_) { failed.push(id); }
      await entry.queue;
    }
    if (erase && Number.isSafeInteger(changedId) && items.length === 0) {
      await browser.storage.local.remove("quell.script." + changedId);
    }
    for (const s of items) {
      if (scriptRegistrations.has(s.id)) continue;
      try {
        const token = crypto.randomUUID();
        const registration = await browser.userScripts.register(options(s, token));
        scriptRegistrations.set(s.id, {
          revision: s.revision, registration, token, id: s.id,
          grants: s.grants, connect: s.connect || [], queue: Promise.resolve(), queueDepth: 0, activeXhr: 0
        });
      } catch (_) { failed.push(s.id); }
    }
    return failed;
  }
  return (items, changedId, erase = false) => {
    pending = pending.catch(() => {}).then(() => sync(items, changedId, erase));
    return pending;
  };
})();
