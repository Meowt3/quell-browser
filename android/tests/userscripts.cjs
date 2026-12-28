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
  for (const url of ['http://example.org','https://sub.example.org','https://example.org.attacker.org','https://example.org@bad.org','https://127.0.0.1/','https://localhost/']) {
    await assert.rejects(api(a,{op:'xhr',url}),/domain/);
  }
  const wild = {id:3,grants:['GM_xmlhttpRequest'],connect:['*.example.org']};
  await assert.rejects(api(wild,{op:'xhr',url:'https://example.org/'}),/domain/);
  await assert.rejects(api(a,{op:'set',key:'__proto__',value:1}),/key/);
});
test('sandbox compat: grant alias, GET empty data, JSON 502, GM.getValues prototype safety', async()=>{
  const saved = Object.create(null);
  const calls = [];
  const api = vm.runInNewContext(source+'\nscriptRequest', {
    browser:{storage:{local:{get:async k=>({[k]:saved[k]}),set:async v=>Object.assign(saved,v)}}},
    URL, Headers, AbortController, Blob, TextDecoder, setTimeout, clearTimeout,
    atob:s=>Buffer.from(s,'base64').toString('binary'),
    btoa:s=>Buffer.from(s,'binary').toString('base64'),
    fetch:async (href, init)=>{
      calls.push({href, method:init.method, body:init.body});
      return new Response('<html>502</html>', {status:502, headers:{'content-type':'text/html'}});
    }
  });
  const s = {id:7,grants:['GM_xmlhttpRequest','GM.getValues'],connect:['example.org']};
  const r = await api(s,{op:'xhr',url:'https://example.org/api',method:'GET',data:''});
  assert.equal(calls[0].body, undefined);
  assert.equal(r.status, 502);
  // Sandbox checks: GM_info.script.grant, GM.getValues(['length']), responseType:'json' on non-JSON
  let capturedInfo = null;
  const apply = engine(async cfg => {
    const mockCall = async raw => {
      const req = JSON.parse(raw);
      if (req.op === 'read') return JSON.stringify({k:'v'});
      if (req.op === 'xhr') return JSON.stringify({status:502,statusText:'Bad Gateway',finalUrl:req.url,responseHeaders:'',mime:'text/html',body:Buffer.from('<html>502</html>').toString('base64')});
      return JSON.stringify(true);
    };
    const sandbox = {
      document:{createElement:()=>({}),head:{appendChild:x=>x},documentElement:{appendChild:x=>x}},
      window:{}, location:{href:'https://example.org/'},
      URL, Headers, TextDecoder, Blob, setTimeout, clearTimeout,
      atob:x=>Buffer.from(x,'base64').toString('binary'),
      btoa:x=>Buffer.from(x,'binary').toString('base64'),
      quellScriptCall:mockCall,
      __capture:res=>{capturedInfo=res;}
    };
    vm.runInNewContext(cfg.js[0].code, sandbox);
    await new Promise(r=>setTimeout(r,20));
    return {unregister:async()=>{}};
  });
  await apply([{...item,id:9,grants:['GM_info','GM.getValues','GM_xmlhttpRequest'],
    code:'(async()=>{const gv=await GM.getValues(["k","length"]);GM_xmlhttpRequest({url:"/x",responseType:"json",onload:res=>__capture({grant:GM_info.script.grant,gv,res})});})();'}]);
  assert.deepEqual([...capturedInfo.grant], ['GM_info','GM.getValues','GM_xmlhttpRequest']);
  assert.equal(capturedInfo.gv.k, 'v');
  assert.equal(capturedInfo.gv.length, undefined);
  assert.equal(capturedInfo.res.status, 502);
  assert.equal(capturedInfo.res.response, null);
  assert.equal(capturedInfo.res.readyState, 4);
});
test('multi-tab xhr_abort isolation, concurrent GM.getValue/setValue, and Blob abort before arrayBuffer', async()=>{
  const signals = [];
  const api = vm.runInNewContext(source+'\nscriptRequest', {
    browser:{storage:{local:{get:async()=>({}),set:async()=>{}}}},
    URL, Headers, AbortController, Blob, TextDecoder, setTimeout, clearTimeout,
    atob:s=>Buffer.from(s,'base64').toString('binary'),
    btoa:s=>Buffer.from(s,'binary').toString('base64'),
    fetch:(_href, init)=>new Promise((_resolve, reject)=>{
      signals.push(init.signal);
      init.signal.addEventListener('abort', ()=>reject(Error('aborted')));
    })
  });
  const s = {id:10,grants:['GM_xmlhttpRequest'],connect:['example.org']};
  const p1 = api(s,{op:'xhr',reqId:1,url:'https://example.org/a'},'1:0');
  const p2 = api(s,{op:'xhr',reqId:1,url:'https://example.org/b'},'2:0');
  await new Promise(r=>setTimeout(r,10));
  await api(s,{op:'xhr_abort',reqId:1},'1:0');
  assert.equal((await p1).aborted, true);
  assert.equal(signals[1].aborted, false);
  await api(s,{op:'xhr_abort',reqId:1},'2:0');
  assert.equal((await p2).aborted, true);

  // Concurrent GM.getValue must not clobber optimistic GM_setValue; Blob abort must skip IPC
  const xhrCalls = [];
  let out = null;
  let releaseRead;
  const apply = engine(async cfg => {
    const mockCall = async raw => {
      const req = JSON.parse(raw);
      if (req.op === 'read') {
        if (!releaseRead) return JSON.stringify({a:1});
        return new Promise(r => { releaseRead = () => r(JSON.stringify({a:1})); });
      }
      if (req.op === 'xhr') xhrCalls.push(req);
      return JSON.stringify(true);
    };
    const slowBlob = {
      arrayBuffer: () => new Promise(r => setTimeout(() => r(new ArrayBuffer(4)), 25))
    };
    const BlobCtor = function() {};
    const sandbox = {
      document:{createElement:()=>({}),head:{appendChild:x=>x},documentElement:{appendChild:x=>x}},
      window:{}, location:{href:'https://example.org/'},
      URL, Headers, TextDecoder, Blob: BlobCtor, setTimeout, clearTimeout,
      atob:x=>Buffer.from(x,'base64').toString('binary'),
      btoa:x=>Buffer.from(x,'binary').toString('base64'),
      quellScriptCall:mockCall,
      __blob:Object.assign(new BlobCtor(), slowBlob),
      __startRead:()=>{ releaseRead = true; },
      __release:()=>{ if (typeof releaseRead === 'function') releaseRead(); },
      __done:v=>{ out = v; }
    };
    vm.runInNewContext(cfg.js[0].code, sandbox);
    await new Promise(r=>setTimeout(r,80));
    return {unregister:async()=>{}};
  });
  await apply([{...item,id:11,grants:['GM_getValue','GM.getValue','GM_setValue','GM_xmlhttpRequest'],
    code:'(async()=>{__startRead();const p=GM.getValue("a");GM_setValue("a",2);setTimeout(()=>__release(),5);await p;const req=GM_xmlhttpRequest({url:"/up",method:"POST",data:__blob});req.abort();setTimeout(()=>__done(GM_getValue("a")),45);})();'}]);
  assert.equal(out, 2);
  assert.equal(xhrCalls.length, 0);
});
test('a delta changes only its own registration, rejects mismatched IDs',async()=>{
  const removed=[], registered=[];
  const apply=engine(async cfg=>{
    const id=cfg.scriptMetadata.id;
    registered.push(id);
    return {unregister:async()=>removed.push(id)};
  });
  await apply([item,{...item,id:2}]);
  await apply([],2);
  assert.deepEqual(removed,[2]);
  await apply([{...item,id:2}],2);
  await apply([{...item,id:3}],2);
  assert.deepEqual(registered,[1,2,2]);
  await apply([]);
  assert.deepEqual(removed,[2,1,2]);
});
test('binary POST and response preserve bytes, blocked headers and redirects stay blocked',async()=>{
  const calls=[];
  const api=vm.runInNewContext(source+'\nscriptRequest',{URL,Headers,AbortController,Blob,setTimeout,clearTimeout,atob,btoa,
    fetch:async (url, init)=>{calls.push(init);return new Response(init.body,{status:200});}});
  const s={id:1,grants:['GM.xmlHttpRequest'],connect:['api.example.org']};
  const r=await api(s,{op:'xhr',url:'https://api.example.org/session/create',method:'POST',
    headers:{Cookie:'secret',Origin:'https://evil.example','Vtrans-Signature':'test','Content-Type':'application/x-protobuf'},
    binary:true,data:'AP+A'});
  const opts=calls[0];
  assert.equal(opts.credentials,'omit');
  assert.equal(opts.redirect,'error');
  assert.equal(opts.headers.get('Cookie'),null);
  assert.equal(opts.headers.get('Origin'),null);
  assert.equal(opts.headers.get('Vtrans-Signature'),'test');
  assert.deepEqual([...new Uint8Array(await r.body.arrayBuffer())],[0,255,128]);
});
test('both GM XHR APIs transmit Blob and cross-realm ArrayBuffer without string coercion',async()=>{
  const sent=[];
  const register=async cfg=>{
    const sandbox={URL,Headers,Blob,TextDecoder,atob,btoa,window:{},location:{href:'https://example.org/'},
      foreign:Uint8Array.of(0,255,128).buffer,
      quellScriptCall:async raw=>{
        const req=JSON.parse(raw);
        sent.push([req.binary,req.data,req.headers['Content-Type']]);
        return JSON.stringify({status:200,body:'AP+A'});
      }};
    vm.runInNewContext(cfg.js[0].code,sandbox);
    await sandbox.window.done;
    return {unregister:async()=>{}};
  };
  await engine(register)([{...item,grants:['GM_xmlhttpRequest','GM.xmlHttpRequest'],
    code:`window.done=Promise.all([GM_xmlhttpRequest({url:'/a',method:'POST',data:foreign}),
      GM.xmlHttpRequest({url:'/b',method:'POST',data:new Blob([foreign],{type:'application/x-protobuf'})})]);`}]);
  assert.deepEqual(sent,[[true,'AP+A',undefined],[true,'AP+A','application/x-protobuf']]);
});
test('delete revokes calls and waits for pending writes before removing GM state', async()=>{
  const order=[];
  let release, started;
  const writing=new Promise(resolve=>{started=resolve});
  const browser={runtime:{id:'quell'},userScripts:{register:async()=>({unregister:async()=>order.push('unregister')})},
    storage:{local:{get:async()=>({}),set:async()=>{started();await new Promise(r=>{release=r});order.push('write')},
      remove:async()=>order.push('delete')}}};
  const api=vm.runInNewContext(source+'\n({applyUserScripts,handleScriptCall,scriptRegistrations})',{browser,crypto:require('node:crypto')});
  await api.applyUserScripts([{...item,grants:['GM_setValue']}]);
  const msg={id:1,token:api.scriptRegistrations.get(1).token,instance:'d1',payload:JSON.stringify({op:'set',key:'k',value:1})};
  const sender={tab:{id:5,incognito:false},id:'quell',frameId:0};
  const job=api.handleScriptCall(msg,sender);
  await writing;
  const deleting=api.applyUserScripts([],1,true);
  await new Promise(r=>setImmediate(r));
  await assert.rejects(api.handleScriptCall(msg,sender),/unauthorized/);
  release();
  await Promise.all([job,deleting]);
  assert.deepEqual(order,['unregister','write','delete']);
});
test('FileReader path sends base64 without touching foreign buffer constructors',async()=>{
  let captured;
  class FileReader {
    readAsDataURL(){this.result='data:application/octet-stream;base64,AP+A';queueMicrotask(()=>this.onload());}
  }
  const register=async cfg=>{
    const data=new Blob([]);
    data.arrayBuffer=()=>{throw Error('foreign realm')};
    const sandbox={URL,Headers,Blob,TextDecoder,atob,btoa,FileReader,data,window:{},location:{href:'https://example.org/'},
      quellScriptCall:async raw=>{captured=JSON.parse(raw);return JSON.stringify({status:200,body:'AP+A'})}};
    vm.runInNewContext(cfg.js[0].code,sandbox);
    await sandbox.window.done;
    return {unregister:async()=>{}};
  };
  await engine(register)([{...item,grants:['GM.xmlHttpRequest'],
    code:"window.done=GM.xmlHttpRequest({url:'/post',method:'POST',data});"}]);
  assert.equal(captured.binary,true);
  assert.equal(captured.data,'AP+A');
});
test('anonymous detached media retries a failed source with bounded CORS and preserves position',async()=>{
  const requests=[];
  class Audio extends EventTarget {
    constructor(url){super();this.src=url;this.error={code:4};this.currentTime=2;this.playbackRate=1;this.paused=false;}
    play(){this.played=true;this.dispatchEvent(new Event('loadeddata'));return Promise.resolve()}
  }
  let clock=0;
  const Wrapped=vm.runInNewContext(source+'\nsandboxAudio(Audio)',{Audio,URL,Blob,AbortController,setTimeout,clearTimeout,
    performance:{now:()=>clock},fetch:async(_,opts)=>{clock+=600;requests.push(opts);return new Response('mock',{headers:{'content-type':'audio/mpeg'}})}});
  for (const [mode,connected] of [['use-credentials',false],['anonymous',true],['anonymous',false]]) {
    const a=new Wrapped('https://cdn.example.org/test');
    a.crossOrigin=mode;a.isConnected=connected;
    a.dispatchEvent(new Event('error'));
    await new Promise(resolve=>setImmediate(resolve));
    assert.equal(!!a.played, !connected&&mode==='anonymous');
    assert.equal(a.currentTime,a.played?2.6:2);
  }
  assert.equal(requests.length,1);
  assert.equal(requests[0].credentials,'omit');
  assert.equal(requests[0].redirect,'error');
  assert.equal(requests[0].mode,'cors');
});
test('extended GM APIs, @connect self, value listeners, onurlchange, and resilient startup', async()=>{
  const saved = Object.create(null);
  const fetched = [];
  const api = vm.runInNewContext(source+'\nscriptRequest', {
    browser:{storage:{local:{get:async k=>({[k]:saved[k]}),set:async v=>Object.assign(saved,v)}}},
    URL, Headers, AbortController, Blob, setTimeout, clearTimeout,
    fetch:async (href)=>{fetched.push(href); return new Response('ok',{status:200});}
  });
  const s = {id:20,grants:['GM_setValues','GM_deleteValues','GM_getValues','GM_xmlhttpRequest'],connect:['self']};
  await api(s,{op:'set_many',entries:{a:1,b:2}});
  assert.deepEqual({...await api(s,{op:'read'})},{a:1,b:2});
  await api(s,{op:'delete_many',keys:['a']});
  assert.deepEqual({...await api(s,{op:'read'})},{b:2});
  await assert.rejects(api(s,{op:'set_many',entries:JSON.parse('{"__proto__":1}')}),/key/);
  await api(s,{op:'xhr',url:'https://video.example.org/api'},'1:0','video.example.org');
  assert.equal(fetched[0],'https://video.example.org/api');
  await assert.rejects(api(s,{op:'xhr',url:'https://other.example.org/api'},'1:0','video.example.org'),/domain/);
  await assert.rejects(api(s,{op:'xhr',url:'https://localhost/api'},'1:0','localhost'),/domain/);

  let result = null;
  const opened = [];
  const copied = [];
  const apply = engine(async cfg => {
    const listeners = {};
    const appended = [];
    const sandbox = {
      document:{
        createElement:tag=>({tag,attrs:{},setAttribute(k,v){this.attrs[k]=v;}}),
        head:{appendChild:n=>{appended.push(n);return n;}}
      },
      window:{
        open:(u,t,f)=>{opened.push([u,t,f]);return {closed:false,close(){}};},
        addEventListener:(ev,fn)=>{(listeners[ev]=listeners[ev]||[]).push(fn);},
        dispatchEvent:ev=>{for(const fn of listeners[ev.type]||[]) fn(ev);}
      },
      location:{href:'https://example.org/page1'},
      navigator:{clipboard:{writeText:async t=>{copied.push(t);}}},
      CustomEvent:class{constructor(type,init){this.type=type;this.detail=init?.detail;}},
      URL, Headers, TextDecoder, Blob, setTimeout, clearTimeout,
      quellScriptCall:async raw=>{
        const req=JSON.parse(raw);
        if(req.op==='read') throw Error('transient storage error');
        return JSON.stringify(true);
      },
      __triggerHash:()=>{sandbox.location.href='https://example.org/page2'; for(const fn of listeners.hashchange||[]) fn();},
      __done:v=>{result={...v,appended};}
    };
    vm.runInNewContext(cfg.js[0].code, sandbox);
    await new Promise(r=>setTimeout(r,20));
    return {unregister:async()=>{}};
  });
  await apply([{...item,id:21,grants:[
    'GM_getValue','GM_setValue','GM_setValues','GM_deleteValues',
    'GM_addValueChangeListener','GM_removeValueChangeListener',
    'GM_addElement','GM_registerMenuCommand','GM_unregisterMenuCommand',
    'GM_setClipboard','GM_openInTab','window.onurlchange'
  ],code:`
    const changes=[];
    const lid=GM_addValueChangeListener('k',(k,o,n)=>changes.push([k,o,n]));
    GM_setValue('k','v1').catch(()=>{});
    GM_removeValueChangeListener(lid);
    GM_setValue('k','v2').catch(()=>{});
    const el=GM_addElement('meta',{name:'quell',textContent:'hi'});
    const mid=GM_registerMenuCommand('Settings',()=>{});
    GM_unregisterMenuCommand(mid);
    GM_setClipboard('copied-text');
    GM_openInTab('https://example.org/help');
    let blockedJs=false;
    try{GM_openInTab('javascript:alert(1)');}catch(_){blockedJs=true;}
    const urls=[];
    const initNull = window.onurlchange === null;
    window.addEventListener('urlchange',e=>urls.push(e.detail.url));
    __triggerHash();
    __done({changes,elTag:el.tag,elName:el.attrs.name,mid,blockedJs,initNull,urls});
  `}]);
  assert.deepEqual([...result.changes].map(x=>[...x]),[['k',undefined,'v1']]);
  assert.equal(result.elTag,'meta');
  assert.equal(result.elName,'quell');
  assert.equal(result.mid,1);
  assert.equal(result.blockedJs,true);
  assert.equal(result.initNull,true);
  assert.deepEqual([...result.urls],['https://example.org/page2']);
  assert.deepEqual(copied,['copied-text']);
  assert.equal(opened[0][0],'https://example.org/help');
});
