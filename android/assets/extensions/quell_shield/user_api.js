"use strict";

// Gecko supplies this registration's metadata in a trusted, isolated API scope.
// Export a string-only transport, never an extension object or a native port.
browser.userScripts.onBeforeScript.addListener(script => {
  const {id, token} = script.metadata;
  // A reload can reuse the same tab, frame and local request counter.
  const instance = crypto.getRandomValues(new Uint32Array(4)).join("-");
  script.defineGlobals({
    quellScriptCall(payload) {
      if (typeof payload !== "string" || payload.length > 6000000) throw new Error("Invalid request");
      return browser.runtime.sendMessage({type:"script_call", id, token, instance, payload});
    }
  });
});
