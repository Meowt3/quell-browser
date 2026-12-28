const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const rust = fs.readFileSync(__dirname+'/../../rust/crates/ext-converter/src/lib.rs','utf8');
const shim = rust.match(/const QUELL_CHROME_SHIM_JS: &str = r#"([\s\S]*?)"#;/)[1];
const isolated = rust.match(/const QUELL_CHROME_ISOLATED_JS: &str = r#"([\s\S]*?)"#;/)[1];

test('reuse only available extension APIs, preserve native methods and ephemeral storage', async()=>{
  const chrome={runtime:{id:'native',getURL:p=>'moz-extension://id/'+p}};
  const browser={runtime:{id:'other'},storage:{local:{get:async()=>({speed:1.5})}},
    scripting:{executeScript:async()=>[42]},browserAction:{openPopup:()=>'ok'},
    i18n:{getMessage:()=> 'ok'},alarms:{create:()=>'alarm'},menus:{create:()=>'menu'}};
  vm.runInNewContext(shim,{chrome,browser});
  assert.equal(chrome.runtime.id,'native');
  assert.equal((await chrome.storage.local.get()).speed,1.5);
  assert.equal(chrome.storage.session,undefined);
  assert.equal(chrome.action,browser.browserAction);
  assert.equal(chrome.browserAction,browser.browserAction);
  assert.equal(chrome.extension.getURL('a.css'),'moz-extension://id/a.css');
  assert.equal(chrome.alarms.create(),'alarm');
  assert.equal(chrome.contextMenus.create(),'menu');
  assert.equal(chrome.i18n.getMessage('name'),'ok');
  assert.equal((await chrome.scripting.executeScript())[0],42);
  assert.equal(chrome.offscreen.Reason.DOM_SCRAPING,'DOM_SCRAPING');
  await assert.rejects(chrome.offscreen.createDocument({}),/unsupported/);
});

test('shim cannot grant absent APIs or create privileged globals on a web page',()=>{
  const page={};
  vm.runInNewContext(shim,page);
  assert.equal(page.chrome,undefined);
  const scope={browser:{runtime:{id:'x'}},chrome:{}};
  vm.runInNewContext(shim,scope);
  assert.equal(scope.chrome.scripting,undefined);
  assert.equal(scope.chrome.tabs,undefined);
  assert.equal(scope.chrome.alarms,undefined);
});

test('isolated shim hides wrappedJSObject, binds window to sandbox, and clones CustomEvent detail safely',()=>{
  const doc = {};
  const parentWin = { name: 'parent' };
  const page = { document: doc, wrappedJSObject: { secret: 1 } };
  const cloned = [];
  class FakeCustomEvent {
    constructor(type, init) {
      this.type = type;
      this.detail = init?.detail;
      this.bubbles = Boolean(init?.bubbles);
    }
  }
  const ctx = vm.createContext({
    window: page,
    self: page,
    top: parentWin,
    parent: parentWin,
    frames: page,
    document: doc,
    wrappedJSObject: page.wrappedJSObject,
    chrome: { runtime: { id: 'ext@crx.quell.browser' } },
    CustomEvent: FakeCustomEvent,
    cloneInto(val, target, opts) {
      assert.equal(target, page);
      assert.equal(opts.cloneFunctions, false);
      assert.equal(opts.wrapReflectors, false);
      if (val && typeof val.fn === 'function') throw new Error('cannot clone function');
      const copy = JSON.parse(JSON.stringify(val));
      cloned.push(copy);
      return copy;
    },
  });
  vm.runInContext(isolated, ctx);
  assert.equal(vm.runInContext('window === globalThis && self === globalThis && frames === globalThis', ctx), true);
  assert.equal(ctx.top, parentWin);
  assert.equal(ctx.parent, parentWin);
  assert.equal(ctx.wrappedJSObject, undefined);
  assert.equal(vm.runInContext('window.wrappedJSObject', ctx), undefined);

  const ev1 = vm.runInContext('new CustomEvent("quell-test", { detail: { value: 42 }, bubbles: true })', ctx);
  assert.equal(ev1.type, 'quell-test');
  assert.equal(ev1.detail.value, 42);
  assert.equal(ev1.bubbles, true);
  assert.equal(cloned.length, 1);

  const ev2 = vm.runInContext('new CustomEvent("no-init")', ctx);
  assert.equal(ev2.type, 'no-init');
  assert.equal(ev2.detail, undefined);

  const ev3 = vm.runInContext('new CustomEvent("local-only", { detail: { fn: () => 1 } })', ctx);
  assert.equal(typeof ev3.detail.fn, 'function');
  assert.equal(cloned.length, 1);
});

test('isolated shim is a no-op outside an extension content script sandbox',()=>{
  const doc = {};
  const page = { document: doc, wrappedJSObject: { untouched: true } };
  const ctx = vm.createContext({
    window: page,
    document: doc,
    wrappedJSObject: page.wrappedJSObject,
    cloneInto: () => ({}),
  });
  vm.runInContext(isolated, ctx);
  assert.equal(ctx.window, page);
  assert.equal(ctx.wrappedJSObject.untouched, true);
});
