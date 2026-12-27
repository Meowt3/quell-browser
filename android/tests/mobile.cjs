// Node + jsdom. Supply layout dimensions explicitly because jsdom has no layout engine.
const {JSDOM} = require("jsdom");
const assert = require("node:assert/strict");
const test = require("node:test");
const fs = require("node:fs");
const path = __dirname + "/../assets/extensions/quell_shield/";
function page(t, width = 384, overflow = 320, mobile = true) {
  const dom = new JSDOM('<main><img><pre>code</pre><div style="overflow-x:auto"><img id=gallery></div></main>', {
    url:"https://site.test", runScripts:"outside-only", pretendToBeVisual:true
  });
  const w = dom.window, doc = w.document;
  t.after(() => w.close());
  Object.defineProperty(w.navigator,"userAgent",{value: mobile ? "Android Mobile" : "Linux x86_64"});
  Object.defineProperty(w.screen,"width",{value:384});
  Object.defineProperties(doc.documentElement, {clientWidth:{value:width},scrollWidth:{value:width+overflow}});
  for (const el of doc.querySelectorAll("body,main,div")) {
    Object.defineProperties(el,{clientWidth:{value:width},scrollWidth:{value:width+overflow}});
  }
  w.HTMLElement.prototype.getBoundingClientRect = function() {
    const size = this.matches("img,pre") ? 704 : width;
    return {left:0,right:size,width:size,height:80};
  };
  w.ResizeObserver = class { observe(){} };
  w.requestAnimationFrame = f => { f(); return 1; };
  w.eval(fs.readFileSync(path+"mobile.js","utf8"));
  return doc;
}
test("a wide image shrinks and code scrolls locally, preserving a gallery", t=>{
  const doc = page(t);
  assert.equal(doc.querySelector("img").getAttribute("data-quell-fit"),"media");
  assert.equal(doc.querySelector("pre").getAttribute("data-quell-fit"),"scroll");
  assert.equal(doc.querySelector("#gallery").hasAttribute("data-quell-fit"),false);
});
test("desktop mode, auto-scaled desktop layouts and fitting mobile pages are untouched", t=>{
  for (const doc of [page(t,384,100,false),page(t,980),page(t,384,0)]) {
    assert.equal(doc.querySelector("[data-quell-fit]"),null);
  }
});
