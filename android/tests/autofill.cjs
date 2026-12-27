// Run with Node and jsdom 26 on NODE_PATH. All values and origins are synthetic.
const { JSDOM } = require("jsdom");
const assert = require("node:assert/strict");
const test = require("node:test");
const src = require("node:fs").readFileSync(__dirname + "/../assets/extensions/quell_shield/autofill.js", "utf8");
const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
function form(t, html, path = "/login") {
  const dom = new JSDOM(html, {url:"https://site.test" + path, runScripts:"outside-only", pretendToBeVisual:true});
  const w = dom.window, reports = [];
  t.after(() => w.close());
  w.HTMLElement.prototype.getBoundingClientRect = () => ({width:160,height:40});
  let receive;
  w.browser = { extension:{inIncognitoContext:false},runtime:{id:"shield",
    onMessage:{addListener:fn => receive=fn},sendMessage:async msg => reports.push(msg)} };
  w.eval(src);
  const el = selector => w.document.querySelector(selector);
  const fill = (overrides = {}) => receive({type:"autofill_apply",isPrivate:false,
    origin:w.location.origin,docKey:reports.at(-1).docKey,username:"demo@site.test",
    password:"", ...overrides},{id:"shield"});
  return {el,fill,reports,w};
}

test("identifier first, no secret sent to step one, transition, no submission of password",async t=>{
  const {el,fill,reports}=form(t,'<form><input type=email id=identifierId autocomplete="username webauthn"><button type=submit>Далее</button></form>');
  assert.equal(reports.at(-1).stage,"username");
  el("form").onsubmit = e => { e.preventDefault(); el("form").innerHTML = '<input type=password autocomplete=current-password><button>Войти</button>'; };
  assert.equal((await fill()).status,"username");
  assert.equal(el("input").value,"demo@site.test");
  await wait(550);
  assert.equal(reports.at(-1).stage,"password");
  let submitted=false;
  el("button").onclick = e => {submitted=true;e.preventDefault()};
  assert.equal((await fill({password:"fixture",continuation:true})).status,"password");
  assert.equal(el("input").value,"fixture");
  assert.equal(submitted,false);
});
test("combined form fills only selected login and emits input",async t=>{
  const {el,fill}=form(t,'<form><input name=username><input type=password></form><aside><input type=search></aside>');
  let changes=0; el("form").oninput=()=>changes++;
  assert.equal((await fill({password:"fixture"})).status,"password");
  assert.equal(el("input").value,"demo@site.test");
  assert.equal(el("input[type=password]").value,"fixture");
  assert.equal(changes,2);
});
test("reject another origin, document or privacy mode",async t=>{
  const {el,fill}=form(t,'<input type=password>');
  for(const arg of [{origin:"https://other.test"},{docKey:"stale"},{isPrivate:true}]) {
    assert.equal((await fill({password:"fixture",...arg})).filled,false);
    assert.equal(el("input").value,"");
  }
});
test("new passwords, hidden fields, OTP, unrelated email, foreign actions excluded",t=>{
  for(const html of ['<input type=password autocomplete=new-password>','<input type=password style="display:none">',
    '<input autocomplete=one-time-code name=username>', '<form><input type=email><button>Subscribe</button></form>',
    '<form action="https://else.test"><input type=password></form>','<input type=password><input type=password>']) {
    assert.equal(form(t,html,"/").reports.at(-1).stage,"none",html);
  }
});
test("do not click ambiguous or unrelated buttons",async t=>{
  const {fill,el}=form(t,'<form><input autocomplete=username><button>Pay</button></form>');
  let clicks=0;el("button").onclick=e=>{clicks++;e.preventDefault()};
  await fill();await wait(250);assert.equal(clicks,0);
});
test("refuse a changed identity or password field",async t=>{
  const {el,fill}=form(t,'<form><input autocomplete=username value=other><input type=password></form>');
  assert.equal((await fill({password:"fixture",continuation:true})).filled,false);
  el("input").oninput=()=>el("input[type=password]").type="text";
  await fill({password:"fixture"});
  assert.equal(el("input[type=text]").value,"");
});
test("separate Next button in a login wizard, do not click if user edits",async t=>{
  const html='<main><h1>Sign in</h1><form><input type=email name=identifier autocomplete=username></form><div><button>Next</button></div></main>';
  for (const edit of [false,true]) {
    const {fill,el,reports}=form(t,html);
    let clicks=0;el("button").onclick=()=>clicks++;
    await fill();
    if (edit) el("input").value="other@site.test";
    await wait(210);assert.equal(clicks,0);assert.equal(reports.filter(m=>m.stage==="enter").length,edit?0:1);
  }
});
test("do not advance unrelated, cross-origin or ambiguous forms",async t=>{
  for (const html of ['<form><input type=email><button>Continue</button></form>',
      '<form><input autocomplete=username><button formaction="https://else.test/">Next</button></form>',
      '<form><input autocomplete=username><button>Next</button><button>Continue</button></form>']) {
    const {fill,w}=form(t,html,"/checkout");
    let clicks=0; w.document.addEventListener("click",e=>{ e.preventDefault(); clicks++; });
    await fill(); await wait(180);assert.equal(clicks,0);
  }
});
test("do not fill password alongside a different identifier on a later step",async t=>{
  const {fill,el}=form(t,'<form><input type=email autocomplete=username value="other@site.test" readonly><input type=password></form>');
  assert.equal((await fill({password:"fixture",continuation:true})).filled,false);
  assert.equal(el("input[type=password]").value,"");
});
test("an existing password cannot be paired with another username", async t=>{
  const {fill,el}=form(t,'<form><input autocomplete=username value=other><input type=password value=existing></form>');
  assert.equal((await fill({password:"fixture"})).filled,false);
  assert.equal(el("input").value,"other");
});
test("unsafe alternative submitter and link never receive credentials", async t=>{
  const {fill,el}=form(t,'<form><input type=password><button formaction="https://else.test/">Enter</button></form>');
  assert.equal((await fill({password:"fixture"})).filled,false);
  assert.equal(el("input").value,"");
});
test("changing identifier cancels the pending step and no click occurs",async t=>{
  const {w,reports,el,fill}=form(t,'<form><input autocomplete=username><button type=button>Continue</button></form>');
  let clicks=0; el("button").onclick=()=>clicks++;
  await fill();
  el("input").value="";
  el("input").dispatchEvent(new w.Event("input",{bubbles:true}));
  await wait(180);
  assert.equal(clicks,0);
  assert.ok(reports.some(r=>r.stage==="cancel"));
});
test("an active newsletter field cannot select another form's password",async t=>{
  const {fill,el}=form(t,'<form><input type=email name=newsletter></form><form><input type=password></form>');
  el("input").focus();
  assert.equal((await fill({password:"fixture"})).filled,false);
});
test("no auto-advance if the document is hidden during application",async t=>{
  const {w,fill,el}=form(t,'<form><input autocomplete=username><button type=button>Continue</button></form>');
  let clicks=0;el("button").onclick=()=>clicks++;
  await fill();
  Object.defineProperty(w.document,"visibilityState",{value:"hidden",configurable:true});
  w.document.dispatchEvent(new w.Event("visibilitychange"));
  await wait(140);
  assert.equal(clicks,0);
});
test("a delayed submit button is rechecked once enabled",async t=>{
  const {el,fill}=form(t,'<form><input autocomplete=username><button type=submit disabled>Next</button></form>');
  let submits=0;el("form").onsubmit=e=>{e.preventDefault();submits++};
  await fill();
  await wait(110);el("button").disabled=false;
  await wait(210);assert.equal(submits,1);
});
test("background routes only to the same active web tab and main frame",async()=>{
  const background = require("node:fs").readFileSync(__dirname + "/../assets/extensions/quell_shield/background.js","utf8");
  const calls=[],native=[];
  let send,report;
  const tab={active:true,id:31,url:"https://site.test/login",incognito:false};
  const port={postMessage:m=>native.push(m),onDisconnect:{addListener(){}},onMessage:{addListener:f=>send=f}};
  const browser={runtime:{id:"shield",connectNative:()=>port,onMessage:{addListener:f=>report=f}},
    webRequest:{onBeforeRequest:{addListener(){}}},
    tabs:{query:async()=>[tab],sendMessage:async(id,msg,opts)=>{if(msg.type==="autofill_apply")calls.push({id,msg,opts});return {status:"password"};}}};
  require("node:vm").runInNewContext(background,{browser,URL,console,setTimeout,clearTimeout});
  const m={origin:"https://site.test",docKey:"a".repeat(32),stage:"username",type:"autofill_form_detected"};
  const from={id:"shield",frameId:0,tab,url:tab.url};
  const count=native.length;
  for(const arg of [{frameId:2},{url:"https://other.test"},{id:"other"},{tab:{...tab,active:false}}]) report(m,{...from,...arg});
  assert.equal(native.length,count);
  report(m,from);
  assert.equal(native.at(-1).webTab,31);
  const apply={...m,type:"autofill_apply",isPrivate:false,webTab:31,request:"fixture",password:"synthetic"};
  for(const arg of [{webTab:32},{origin:"https://other.test"},{isPrivate:true}]) send({...apply,...arg});
  await wait(10);assert.equal(calls.length,0);
  send(apply);await wait(10);
  assert.equal(calls.length,1);assert.equal(calls[0].id,31);assert.equal(calls[0].opts.frameId,0);
  assert.equal(native.at(-1).status,"password");
  const pending={...apply,request:"pending"};
  send(pending);
  send({type:"autofill_cancel",webTab:31,docKey:m.docKey,request:pending.request});
  await wait(10);assert.equal(calls.length,1);
});
test("do not pair a password with another account in a hidden login",async t=>{
  const {fill,el}=form(t,'<form><input type=hidden name=login value=other><input type=password></form>');
  assert.equal((await fill({password:"fixture",continuation:true})).filled,false);
  assert.equal(el("input[type=password]").value,"");
});
test("typing in a replacement SPA login cancels the previous account",async t=>{
  const {w,reports,el,fill}=form(t,'<form><input autocomplete=username><button type=button>Continue</button></form>');
  el("button").onclick=()=>el("form").innerHTML='<input name=login>';
  await fill();
  await wait(140);
  el("input").value="another";
  el("input").dispatchEvent(new w.Event("input",{bubbles:true}));
  assert.ok(reports.some(r=>r.stage==="cancel"));
});

test("wizard with identifier in section and Next in footer advances exactly once",async t=>{
  const {fill,el,reports}=form(t,'<form><section><input name=identifier autocomplete="username webauthn"><input type=password aria-hidden=true></section><footer><button id=identifierNext value=1>Далее</button></footer></form><form></form>');
  let submits=0,clicks=0;
  el("button").onclick=()=>clicks++;
  el("form").onsubmit=e=>{e.preventDefault();assert.equal(e.submitter,el("button"));submits++};
  await fill();await wait(360);
  assert.equal(submits,1);
  assert.equal(clicks,0);
  assert.equal(reports.filter(m=>m.stage==="advance").length,1);
});
test("a single wizard can put its footer outside the section and form",async t=>{
  const {fill,el,reports}=form(t,'<div role=main><section><form><input autocomplete=username><input hidden autocomplete=one-time-code></form></section><footer><button><span>Continue</span></button></footer></div>');
  let clicks=0;el("button").onclick=()=>clicks++;
  await fill();await wait(300);assert.equal(clicks,0);
  assert.equal(reports.filter(m=>m.stage==="enter").length,1);
});
test("never advance through a visible OTP, another form, dialog or ambiguous footer",async t=>{
  for (const html of [
    '<form><section><input autocomplete=username><input autocomplete=one-time-code></section><button>Next</button></form>',
    '<main><form><input autocomplete=username></form><form><button>Next</button></form></main>',
    '<main><section><input autocomplete=username></section><div role=dialog><button>Continue</button></div></main>',
    '<main><form><section><input autocomplete=username></section></form><button>Next</button><button>Continue</button></main>'
  ]) {
    const {w,fill,reports}=form(t,html);
    let clicks=0;w.document.onclick=e=>{e.preventDefault();clicks++};
    await fill();await wait(180);assert.equal(clicks,0);
    assert.ok(!reports.some(m=>["enter","advance"].includes(m.stage)));
  }
});

test("formless identifier requests native Enter once, never a click or untrusted continuation",async t=>{
  const {w,reports,el,fill}=form(t,'<main><section><input id=identifierId autocomplete="username webauthn"></section><div id=identifierNext><button>Далее</button></div></main>');
  let clicks=0;el("button").onclick=()=>clicks++;
  await fill();await wait(300);
  assert.equal(reports.filter(m=>m.stage==="enter").length,1);
  el("input").dispatchEvent(new w.KeyboardEvent("keydown",{key:"Enter",bubbles:true}));
  assert.equal(reports.filter(m=>m.stage==="advance").length,0);
  assert.equal(clicks,0);
});
test("do not send Enter after focus moves or the selected identity changes",async t=>{
  const {reports,el,fill}=form(t,'<main><input autocomplete=username><button>Next</button></main>');
  await fill();el("button").focus();await wait(200);
  assert.ok(!reports.some(m=>["enter","advance"].includes(m.stage)));
});
