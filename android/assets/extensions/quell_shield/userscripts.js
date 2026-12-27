"use strict";

const scriptRegistrations = new Map();

async function scriptRequest(script, request) {
  const allowed = (...names) => names.some(name => script.grants.includes(name));
  if (request.op === "xhr") {
    if (!allowed("GM_xmlhttpRequest", "GM.xmlHttpRequest", "GM.xmlhttpRequest")) throw Error("grant");
    const url = new URL(request.url);
    const matches = script.connect.some(domain => {
      const host = domain.replace(/^\*\./, "");
      return url.hostname === host || url.hostname.endsWith("." + host);
    });
    if (!matches || url.protocol !== "https:" || url.port || url.username || url.password) throw Error("domain");
    const method = String(request.method || "GET").toUpperCase();
    if (!["GET", "HEAD", "POST", "PUT", "DELETE", "PATCH"].includes(method)) throw Error("method");
    const headers = new Headers();
    for (const [name, value] of Object.entries(request.headers || {})) {
      if (!/^(?:cookie|host|origin|referer|proxy-.*|sec-.*|connection|content-length|set-cookie)$/i.test(name)) {
        headers.set(name, String(value));
      }
    }
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), Math.min(90000, Math.max(1000, +request.timeout || 30000)));
    try {
      const body = request.binary ? Uint8Array.from(atob(request.data), c => c.charCodeAt(0)) : request.data;
      const response = await fetch(url.href, {method, headers, body, credentials:"omit",
        redirect:"error", referrerPolicy:"no-referrer", signal:controller.signal});
      const reader = response.body?.getReader();
      const parts = [];
      let size = 0;
      while (reader) {
        const {done, value} = await reader.read();
        if (done) break;
        size += value.byteLength;
        if (size > 12 * 1024 * 1024) {
          controller.abort();
          throw Error("response size");
        }
        parts.push(value);
      }
      return {status:response.status, statusText:response.statusText, finalUrl:response.url,
        responseHeaders:Array.from(response.headers, pair => pair.join(": ")).join("\r\n"),
        mime:response.headers.get("content-type"), body:new Blob(parts)};
    } finally { clearTimeout(timeout); }
  }
  const store = "quell.script." + script.id;
  const reading = request.op === "read";
  if (reading && !allowed("GM_getValue", "GM.getValue", "GM.getValues", "GM_listValues", "GM.listValues")) throw Error("grant");
  if (request.op === "set" && !allowed("GM_setValue", "GM.setValue")) throw Error("grant");
  if (request.op === "delete" && !allowed("GM_deleteValue", "GM.deleteValue")) throw Error("grant");
  if (!["read","set","delete"].includes(request.op)) throw Error("operation");
  const values = Object.assign(Object.create(null), (await browser.storage.local.get(store))[store]);
  if (reading) return values;
  if (typeof request.key !== "string" || request.key.length > 512) throw Error("key");
  if (request.op === "delete") delete values[request.key];
  else values[request.key] = request.value;
  if (JSON.stringify(values).length > 512 * 1024) throw Error("storage size");
  await browser.storage.local.set({[store]:values});
  return true;
}

async function handleScriptCall(msg, sender) {
  const script = scriptRegistrations.get(msg.id);
  if (!script || !script.token || script.token !== msg.token || sender.tab?.incognito !== false ||
      sender.id !== browser.runtime.id || typeof msg.payload !== "string") throw Error("unauthorized");
  const request = JSON.parse(msg.payload);
  if (request.op !== "xhr") {
    script.queue = script.queue.catch(() => {}).then(() => scriptRequest(script, request));
    return JSON.stringify(await script.queue);
  }
  const result = await scriptRequest(script, request);
  const bytes = new Uint8Array(await result.body.arrayBuffer());
  result.body = encodeScriptBytes(bytes);
  return JSON.stringify(result);
}

function encodeScriptBytes(bytes) {
  const chunks = [];
  for (let i=0; i<bytes.length; i+=16384) chunks.push(String.fromCharCode(...bytes.subarray(i,i+16384)));
  return btoa(chunks.join(""));
}

// Serialized as source by the trusted background. Runs only in the user-script sandbox.
function installScriptGlobals(info, encodeBytes) {
  const grants = info.script.grants;
  const GM = {info};
  globalThis.GM = GM;
  globalThis.GM_info = info;
  function expose(legacy, modern, fn) {
    if (grants.includes("GM_" + legacy)) globalThis["GM_" + legacy] = fn;
    if (grants.includes("GM." + modern)) GM[modern] = async (...args) => fn(...args);
  }
  expose("addStyle","addStyle", css => {
    const node = document.createElement("style");
    node.textContent = css;
    return (document.head || document.documentElement).appendChild(node);
  });
  expose("log","log", (...args) => console.log(...args));
  expose("notification","notification", options => {
    const node = document.createElement("div");
    node.textContent = String(options?.text ?? options).slice(0,300);
    node.style.cssText = "position:fixed;bottom:16px;left:16px;right:16px;padding:12px;background:#222;color:white;z-index:2147483647;pointer-events:none";
    document.documentElement.appendChild(node);
    setTimeout(() => node.remove(), 4000);
  });
  const call = async request => JSON.parse(await quellScriptCall(JSON.stringify(request)));
  const values = Object.create(null);
  const get = (key, fallback) => Object.hasOwn(values,key) ? values[key] : fallback;
  expose("getValue","getValue",get);
  expose("listValues","listValues",() => Object.keys(values));
  if (grants.includes("GM.getValues")) GM.getValues = async defaults => {
    const keys = Array.isArray(defaults) ? defaults : Object.keys(defaults ?? values);
    return Object.fromEntries(keys.map(key => [key, get(key, defaults?.[key])]));
  };
  expose("setValue","setValue",(key,value) => {
    values[key] = value;
    return call({op:"set",key,value});
  });
  expose("deleteValue","deleteValue",key => {
    delete values[key];
    return call({op:"delete",key});
  });
  function xhr(opts) {
    let cancelled = false;
    const run = async () => {
      let {data} = opts;
      if (data instanceof Blob) data = await data.arrayBuffer();
      if (data instanceof ArrayBuffer) data = new Uint8Array(data);
      const binary = ArrayBuffer.isView(data);
      if (binary) data = encodeBytes(new Uint8Array(data.buffer,data.byteOffset,data.byteLength));
      else if (data != null) data = String(data);
      const res = await call({op:"xhr",url:String(opts.url),method:opts.method,headers:opts.headers,
        data,binary,timeout:opts.timeout});
      if (cancelled) throw Error("aborted");
      const bytes = Uint8Array.from(atob(res.body), c => c.charCodeAt(0));
      delete res.body;
      if (opts.responseType === "blob") res.response = new Blob([bytes],{type:res.mime || ""});
      else if (opts.responseType === "arraybuffer") res.response = bytes.buffer;
      else {
        res.responseText = new TextDecoder().decode(bytes);
        res.response = opts.responseType === "json" ? JSON.parse(res.responseText) : res.responseText;
      }
      return res;
    };
    const promise = run();
    promise.then(result => opts.onload?.(result), err => {if (!cancelled) opts.onerror?.({error:String(err)});});
    promise.abort = () => {cancelled = true; opts.onabort?.();};
    return promise;
  }
  if (grants.includes("GM_xmlhttpRequest")) globalThis.GM_xmlhttpRequest = xhr;
  if (grants.includes("GM.xmlHttpRequest") || grants.includes("GM.xmlhttpRequest")) GM.xmlHttpRequest = GM.xmlhttpRequest = xhr;
  if (grants.some(g => /^GM[._](?:getValues?|listValues)$/.test(g))) {
    return call({op:"read"}).then(stored => Object.assign(values, stored));
  }
}

// Gecko selects matching documents. No page listener or polling is installed.
const applyUserScripts = (() => {
  let pending = Promise.resolve();
  function options(s, token) {
    const info = JSON.stringify({scriptHandler:"Quell",script:{
      name:s.name, namespace:s.namespace, version:s.version, matches:s.matches, grants:s.grants
    }});
    const init = "(" + installScriptGlobals.toString() + ")(" + info + "," + encodeScriptBytes.toString() + ")";
    const code = "(function(){const ready=" + init + ";const run=function(){\n" + s.code +
      "\n}; if(ready) ready.then(()=>run.call(window)); else run.call(window);})();";
    return {
      matches:s.matches, excludeGlobs:s.excludeGlobs, scriptMetadata:{id:s.id,token},
      excludeMatches:[...s.excludeMatches, "https://addons.mozilla.org/*",
        "https://accounts.firefox.com/*", "https://oauth.accounts.firefox.com/*",
        "https://chromewebstore.google.com/*"],
      cookieStoreId:"firefox-default", allFrames:s.allFrames, runAt:s.runAt, js:[{code}]
    };
  }
  async function sync(items) {
    const wanted = new Map(items.map(s => [s.id,s.revision]));
    const failed = [];
    for (const [id, entry] of scriptRegistrations) {
      if (wanted.get(id) === entry.revision) continue;
      try {
        await entry.registration.unregister();
        scriptRegistrations.delete(id);
      } catch (_) { failed.push(id); }
    }
    for (const s of items) {
      if (scriptRegistrations.has(s.id)) continue;
      try {
        const token = crypto.randomUUID();
        const registration = await browser.userScripts.register(options(s, token));
        scriptRegistrations.set(s.id, {revision:s.revision, registration, token, id:s.id,
          grants:s.grants,connect:s.connect || [],queue:Promise.resolve()});
      } catch (_) { failed.push(s.id); }
    }
    return failed;
  }
  return items => {
    pending = pending.catch(() => {}).then(() => sync(items));
    return pending;
  };
})();
