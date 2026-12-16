(function () {
  // True Stealth Mode privacy bridge in MAIN world.
  // In Zero-Tamper Native Stealth Mode, zero prototypes are modified; GeckoView C++ prefs
  // and native RFP targets handle identity, WebGL, NetInfo, WebRTC, storage, and locale cleanly.
  // Deterministic noise and Compatibility overrides are injected synchronously via
  // browser.contentScripts.register() before page scripts execute.
  try {
    const SHIELD_SYM = Symbol.for("dextop.shield.v1");
    if (window[SHIELD_SYM]) return;

    const state = {
      stealthMode: true,
      fpMode: "STANDARD"
    };

    window.addEventListener("dextop-privacy-state", (ev) => {
      try {
        const raw = ev && ev.detail;
        const parsed = typeof raw === "string" ? JSON.parse(raw) : raw;
        if (!parsed || typeof parsed !== "object") return;
        if (typeof parsed.stealthMode === "boolean") {
          state.stealthMode = parsed.stealthMode;
        }
        if (typeof parsed.fingerprintingMode === "string") {
          state.fpMode = parsed.fingerprintingMode;
        }
      } catch (e) {}
    });
  } catch (e) {
    // Non-fatal privacy shield guard
  }
})();
