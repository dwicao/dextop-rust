// Per-site visual tweaks ("Boosts" Lite): font zoom, tint preset, banner hiding, custom CSS.
// Applies a single <style id="dextop-site-boost"> tag and removes it cleanly when reset.
(function () {
  if (window.__dextopBoostsInstalled) return;
  window.__dextopBoostsInstalled = true;

  const STYLE_ID = "dextop-site-boost";
  const MAX_CUSTOM_CSS_LEN = 8192;

  const BANNER_HIDE_CSS = [
    "[id*=\"cookie-banner\" i]",
    "[class*=\"cookie-banner\" i]",
    "[id*=\"cookie-consent\" i]",
    "[class*=\"cookie-consent\" i]",
    "[class*=\"consent-banner\" i]",
    "[id*=\"gdpr-banner\" i]",
    "[class*=\"newsletter-popup\" i]",
    "[class*=\"subscribe-modal\" i]"
  ].join(",") + "{display:none!important}";

  function buildBoostCss(config) {
    if (!config || typeof config !== "object") return "";
    const parts = [];
    const zoom = Number(config.fontZoomPct) || 100;
    if (zoom !== 100 && zoom >= 75 && zoom <= 150) {
      parts.push("html{font-size:" + Math.round(zoom) + "%!important}");
    }
    const tint = String(config.tintPreset || "DEFAULT").toUpperCase();
    if (tint === "SEPIA") {
      parts.push("html{filter:sepia(0.28) contrast(0.97)!important}");
    } else if (tint === "HIGH_CONTRAST") {
      parts.push("html{filter:contrast(1.18) saturate(1.06)!important}");
    } else if (tint === "OLED") {
      parts.push("html,body{background:#000000!important}");
    }
    if (config.hideBanners) {
      parts.push(BANNER_HIDE_CSS);
    }
    const customCss = String(config.customCss || "").trim();
    if (customCss) {
      parts.push(customCss.slice(0, MAX_CUSTOM_CSS_LEN));
    }
    return parts.join("\n");
  }

  function applyBoost(config) {
    const css = buildBoostCss(config);
    const existing = document.getElementById(STYLE_ID);
    if (!css) {
      if (existing) existing.remove();
      return;
    }
    if (existing) {
      if (existing.textContent !== css) existing.textContent = css;
      return;
    }
    const root = document.documentElement || document.head;
    if (!root) return;
    const style = document.createElement("style");
    style.id = STYLE_ID;
    style.textContent = css;
    root.appendChild(style);
  }

  function requestInitialBoost() {
    const host = window.location.hostname || "";
    if (!host || typeof browser === "undefined" || !browser.runtime || !browser.runtime.sendMessage) return;
    try {
      browser.runtime
        .sendMessage({ type: "getSiteBoost", host })
        .then((res) => {
          if (res && res.boost) applyBoost(res.boost);
        })
        .catch(() => {});
    } catch (e) {}
  }

  if (typeof browser !== "undefined" && browser.runtime && browser.runtime.onMessage) {
    browser.runtime.onMessage.addListener((msg) => {
      if (!msg || !msg.type) return;
      if (msg.type === "dextopApplySiteBoost") {
        const host = String(window.location.hostname || "").toLowerCase();
        const target = String(msg.host || "").toLowerCase();
        if (!target || host === target || host.endsWith("." + target)) {
          applyBoost(msg.boost || null);
        }
      }
    });
  }

  if (document.documentElement) {
    requestInitialBoost();
  } else {
    document.addEventListener("DOMContentLoaded", requestInitialBoost, { once: true });
  }

  window.__dextopBoostsHelpers = {
    buildBoostCss,
    applyBoost,
    STYLE_ID
  };
})();
