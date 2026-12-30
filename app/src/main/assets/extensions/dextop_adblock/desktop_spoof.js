(function () {
  // Desktop viewport initial-scale stabilizer + compatibility fallback.
  // Primary fingerprint & privacy protections run natively in Gecko C++ and, when
  // deterministic noise / compat mode is enabled, synchronously via dynamic MAIN contentScript.
  try {
    const SHIELD_SYM = Symbol.for("dextop.shield.v1");
    const origUa = (navigator && navigator.userAgent) || "";
    const isDesktopUa =
      origUa.length > 0 && !/Android|Mobile|iPhone|iPad|iPod/i.test(origUa);

    if (isDesktopUa) {
      let compatApplied = false;
      const applyFallbackDesktopCompat = () => {
        if (compatApplied || window[SHIELD_SYM]) return;
        compatApplied = true;
        const navProto = Object.getPrototypeOf(navigator);
        try {
          Object.defineProperty(navProto, "maxTouchPoints", {
            configurable: true,
            enumerable: true,
            get: () => 0
          });
        } catch (e) {}

        const rawW = Number(window.screen && window.screen.width) || 0;
        const rawH = Number(window.screen && window.screen.height) || 0;
        if (rawW < 1280 || rawW < rawH) {
          const targetW = Math.max(rawW, 1920);
          const targetH = Math.max(rawH, 1080);
          const screenProto = Object.getPrototypeOf(window.screen);
          for (const [prop, val] of [
            ["width", targetW],
            ["availWidth", targetW],
            ["height", targetH],
            ["availHeight", Math.max(0, targetH - 40)]
          ]) {
            try {
              Object.defineProperty(screenProto, prop, {
                configurable: true,
                enumerable: true,
                get: () => val
              });
            } catch (e) {}
          }
        }
      };

      window.addEventListener("dextop-privacy-state", (ev) => {
        try {
          const raw = ev && ev.detail;
          const parsed = typeof raw === "string" ? JSON.parse(raw) : raw;
          if (
            parsed &&
            parsed.stealthMode === false &&
            String(parsed.fingerprintingMode || "").toUpperCase() !== "OFF"
          ) {
            applyFallbackDesktopCompat();
          }
        } catch (e) {}
      });
    }

    // Lock responsive sites that set width=device-width without initial-scale (e.g. GitHub) to 1.0 scale
    // only on wide/desktop viewports (>= 900px) so narrow phone viewports running a 1280px desktop layout
    // never snap to extreme zoom-in at DOMContentLoaded.
    const lockResponsiveInitialScale = () => {
      try {
        if (window !== window.top || !document.head) return;
        if ((window.innerWidth || 0) < 900) return;
        const meta = document.querySelector('meta[name="viewport"]');
        if (!meta) return;
        const content = meta.getAttribute("content") || "";
        if (/width\s*=\s*device-width/i.test(content) && !/initial-scale\s*=/i.test(content)) {
          meta.setAttribute("content", `${content.replace(/,\s*$/, "")}, initial-scale=1.0`);
        }
      } catch (e) {}
    };

    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", lockResponsiveInitialScale, { once: true });
    } else {
      lockResponsiveInitialScale();
    }
    window.addEventListener("turbo:load", lockResponsiveInitialScale);
    window.addEventListener("popstate", lockResponsiveInitialScale);
  } catch (e) {
    // Non-fatal safeguard
  }
})();
