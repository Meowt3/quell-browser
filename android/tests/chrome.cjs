const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const rust = fs.readFileSync(__dirname+'/../../rust/crates/ext-converter/src/lib.rs','utf8');
const shim = rust.match(/const QUELL_CHROME_SHIM_JS: &str = r#"([\s\S]*?)"#;/)[1];

test('reuse only available extension APIs, preserve native methods and ephemeral storage', async()=>{
  const chrome={runtime:{id:'native'}};
  const browser={runtime:{id:'other'},storage:{local:{get:async()=>({speed:1.5})}},
    scripting:{executeScript:async()=>[42]},browserAction:{},i18n:{getMessage:()=> 'ok'}};
  vm.runInNewContext(shim,{chrome,browser});
  assert.equal(chrome.runtime.id,'native');
  assert.equal((await chrome.storage.local.get()).speed,1.5);
  assert.equal(chrome.storage.session,undefined);
  assert.equal(chrome.action,browser.browserAction);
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
});
