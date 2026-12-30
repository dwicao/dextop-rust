(function () {
  // True Stealth Mode privacy marker in MAIN world.
  // In Zero-Tamper Native Stealth Mode, zero prototypes are modified; GeckoView C++ prefs
  // and native RFP targets handle identity, WebGL, NetInfo, WebRTC, storage, and locale cleanly.
  // Deterministic noise and Compatibility overrides are injected synchronously via
  // browser.contentScripts.register() before page scripts execute.
  try {
    const SHIELD_SYM = Symbol.for("dextop.shield.v1");
    if (window[SHIELD_SYM]) return;
  } catch (e) {
    // Non-fatal privacy shield guard
  }
})();
