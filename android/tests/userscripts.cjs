const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const source = fs.readFileSync(__dirname+'/../assets/extensions/quell_shield/userscripts.js','utf8');
const item = {id:1, revision:1, name:'Test', version:'1', matches:['https://example.org/*'],
  grants:['GM_addStyle'], excludeMatches:[], excludeGlobs:['*admin*'], allFrames:false,
  runAt:'document_end',code:'document.ok = GM_info.script.name; document.style=GM_addStyle("p{}"); document.priv = typeof browser;'};
function engine(register) {
  return vm.runInNewContext(source+'\napplyUserScripts', {crypto:require('node:crypto'),browser:{userScripts:{register}}});
}
test('register once, exclude private and stores, run with minimal globals, unregister on disable', async()=>{
  const regs=[]; let removed=0;
  const apply = engine(async cfg => {regs.push(cfg); return {unregister:async()=>removed++}});
  await apply([]); assert.equal(regs.length,0);
  await Promise.all([apply([item]),apply([item])]);
  assert.equal(regs.length,1);
  const cfg = regs[0];
  assert.equal(cfg.cookieStoreId,'firefox-default');
  assert.equal(cfg.runAt,'document_end');
  assert.equal(cfg.allFrames,false);
  assert.ok(cfg.excludeMatches.includes('https://addons.mozilla.org/*'));
  assert.equal(cfg.excludeGlobs[0],'*admin*');
  const document={createElement:()=>({}),head:{appendChild:x=>x}};
  vm.runInNewContext(cfg.js[0].code,{document,window:{}});
  assert.equal(document.ok,'Test'); assert.equal(document.style.textContent,'p{}');
  assert.equal(document.priv,'undefined');
  await apply([{...item,revision:2}]); assert.equal(removed,1);
  await apply([]); assert.equal(removed,2);
});
test('registration failure is isolated, no fallback to eval or tabs.executeScript',async()=>{
  const apply=engine(async cfg=>{if(cfg.matches[0]==='bad') throw Error('rejected');return {unregister:async()=>{}}});
  const failed=await apply([{...item,id:2,matches:['bad']},item]);
  assert.deepEqual([...failed],[2]);
  assert.equal((await apply([item])).length,0);
});
test('GM values stay per script and network access requires a declared HTTPS host', async()=>{
  const saved = Object.create(null);
  const api = vm.runInNewContext(source+'\nscriptRequest', {
    browser:{storage:{local:{
      get:async k=>({[k]:saved[k]}),
      set:async v=>Object.assign(saved,v)
    }}}, URL, Headers, AbortController, setTimeout, clearTimeout
  });
  const a={id:1,grants:['GM_setValue','GM_getValue','GM_xmlhttpRequest'],connect:['example.org']};
  await api(a,{op:'set',key:'test',value:42});
  assert.equal((await api(a,{op:'read'})).test,42);
  assert.equal((await api({...a,id:2},{op:'read'})).test,undefined);
  await assert.rejects(api({...a,grants:[]},{op:'read'}));
  await assert.rejects(api({...a,grants:[]},{op:'set',key:'test',value:1}));
  for (const url of ['http://example.org','https://example.org.attacker.org','https://example.org@bad.org','https://127.0.0.1/']) {
    await assert.rejects(api(a,{op:'xhr',url}),/domain/);
  }
});
