// Opt-in CMP cookie consent auto-rejecter inspired by duckduckgo/autoconsent (MPL-2.0).
// Clicks explicit "Reject All" / "Decline" buttons on major CMPs so scroll-locks clear cleanly,
// instead of blindly hiding overlays with cosmetic CSS.
(function () {
  "use strict";
  if (window.__dextopAutoconsentInstalled) return;
  window.__dextopAutoconsentInstalled = true;

  let enabled = false;
  let acted = false;
  let tries = 0;
  const MAX_TRIES = 12;

  const CMP_REJECT_SELECTORS = [
    // OneTrust
    "#onetrust-reject-all-handler",
    ".ot-pc-refuse-all-handler",
    // Cookiebot
    "#CybotCookiebotDialogBodyButtonDecline",
    // Didomi
    "#didomi-notice-disagree-button",
    // Quantcast / TCF
    ".qc-cmp2-summary-buttons button[mode='secondary']",
    // Sourcepoint / TrustArc
    ".sp_choice_type_REJECT_ALL",
    ".truste_button_2",
    // Google Funding Choices
    ".fc-cta-do-not-consent",
    // CookieYes / Complianz / Osano / Usercentrics / Klaro / Borlabs / Iubenda / Termly / Civic
    ".cky-btn-reject",
    ".cmplz-deny",
    ".osano-cm-deny",
    "button[data-testid='uc-deny-all-button']",
    ".cn-decline",
    "#CookieBoxSaveButton[data-accept='false']",
    ".iubenda-cs-reject-btn",
    "#ccc-reject-settings",
    "button[data-tid='banner-decline']",
    ".cmpboxbtnno",
    ".cc-deny"
  ];

  const REJECT_TEXT_RE = /^(reject( all)?|decline( all)?|deny( all)?|refuse( all)?|do not accept|only necessary|necessary only|use necessary cookies only|essential only|disagree|tolak( semua)?|hanya yang diperlukan)$/i;

  function isVisible(el) {
    if (!el || el.disabled) return false;
    const rect = el.getBoundingClientRect();
    if (rect.width < 12 || rect.height < 12) return false;
    const st = window.getComputedStyle(el);
    return st && st.display !== "none" && st.visibility !== "hidden" && Number(st.opacity || "1") > 0;
  }

  function clickEl(el) {
    try {
      acted = true;
      el.click();
      // Restore scroll-lock if a CMP forgot to unlock body after reject.
      setTimeout(() => {
        try {
          if (document.documentElement && document.documentElement.style.overflow === "hidden") {
            document.documentElement.style.overflow = "";
          }
          if (document.body && document.body.style.overflow === "hidden") {
            document.body.style.overflow = "";
          }
        } catch (e) {}
      }, 250);
      return true;
    } catch (e) {
      return false;
    }
  }

  function attemptReject() {
    if (!enabled || acted || tries >= MAX_TRIES) return;
    tries += 1;
    for (let i = 0; i < CMP_REJECT_SELECTORS.length; i++) {
      const el = document.querySelector(CMP_REJECT_SELECTORS[i]);
      if (isVisible(el)) {
        clickEl(el);
        return;
      }
    }
    // Narrow fallback: only inside obvious consent dialog containers, strict allowlist text.
    const dialogs = document.querySelectorAll(
      "[role='dialog'], [aria-modal='true'], [id*='cookie' i], [class*='cookie' i], [id*='consent' i], [class*='consent' i]"
    );
    for (let d = 0; d < dialogs.length && d < 8; d++) {
      const box = dialogs[d];
      if (!isVisible(box)) continue;
      const btns = box.querySelectorAll("button, [role='button']");
      for (let b = 0; b < btns.length && b < 24; b++) {
        const btn = btns[b];
        if (!isVisible(btn)) continue;
        const label = (btn.innerText || btn.textContent || "").replace(/\s+/g, " ").trim();
        if (label.length > 0 && label.length <= 36 && REJECT_TEXT_RE.test(label)) {
          clickEl(btn);
          return;
        }
      }
    }
  }

  function schedule() {
    if (!enabled || acted) return;
    attemptReject();
    if (!acted && tries < MAX_TRIES) {
      setTimeout(schedule, tries < 4 ? 450 : 900);
    }
  }

  function askState() {
    try {
      browser.runtime.sendMessage({ type: "getAutoconsentState", url: location.href }).then((res) => {
        if (res && res.enabled === true) {
          enabled = true;
          schedule();
        }
      }).catch(() => {});
    } catch (e) {}
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", askState, { once: true });
  } else {
    askState();
  }
})();
