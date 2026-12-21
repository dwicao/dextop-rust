// Executed in MAIN world at document_start on video platforms.
// 1) Mirrors Mozilla's official Video Background Play Fix so minimizing the app,
//    switching tabs, or locking the screen does not pause audio/video.
// 2) While Android Picture-in-Picture is active, blocks rogue page-script
//    auto-pauses (blur / pagehide / freeze / resize / IntersectionObserver)
//    unless the user explicitly pressed Pause via PiP/notification/headset.
(function () {
  try {
    const path = (window.location.pathname || "").toLowerCase();
    if (
      path === "/live_chat" ||
      path.indexOf("/live_chat/") === 0 ||
      path === "/live_chat_replay" ||
      path.indexOf("/live_chat_replay/") === 0
    ) {
      return;
    }
    if (window.__dextopBgPlayFixInstalled) return;
    window.__dextopBgPlayFixInstalled = true;

    const defineVisible = (target, prop, value) => {
      try {
        Object.defineProperty(target, prop, {
          configurable: true,
          enumerable: true,
          get: () => value
        });
      } catch (e) {}
    };

    const docProto = Document.prototype;
    defineVisible(docProto, "hidden", false);
    defineVisible(docProto, "visibilityState", "visible");
    defineVisible(docProto, "webkitHidden", false);
    defineVisible(docProto, "webkitVisibilityState", "visible");
    defineVisible(docProto, "mozHidden", false);

    let pipActive = false;
    let userPausedInPip = false;
    let allowPauseUntil = 0;

    const stopVisibility = (ev) => {
      try {
        ev.stopImmediatePropagation();
      } catch (e) {}
    };

    for (const evt of ["visibilitychange", "webkitvisibilitychange", "mozvisibilitychange"]) {
      window.addEventListener(evt, stopVisibility, true);
      document.addEventListener(evt, stopVisibility, true);
    }

    const stopPipLifecycleBlur = (ev) => {
      if (!pipActive) return;
      try {
        ev.stopImmediatePropagation();
      } catch (e) {}
    };
    for (const evt of ["blur", "pagehide", "freeze"]) {
      window.addEventListener(evt, stopPipLifecycleBlur, true);
      document.addEventListener(evt, stopPipLifecycleBlur, true);
    }

    const origPause = HTMLMediaElement.prototype.pause;
    let blockedLogCount = 0;
    HTMLMediaElement.prototype.pause = function () {
      if (
        pipActive &&
        !userPausedInPip &&
        Date.now() > allowPauseUntil &&
        this.tagName === "VIDEO" &&
        !this.paused &&
        !this.ended &&
        (Number(this.videoWidth) || 0) > 0 &&
        this.readyState >= 2
      ) {
        if (blockedLogCount < 10) {
          blockedLogCount++;
          try {
            const stack = String((new Error("pip-auto-pause")).stack || "").slice(0, 400);
            window.dispatchEvent(
              new CustomEvent("dextop-pip-debug", {
                detail: JSON.stringify({
                  reason: "blocked-pause",
                  vis: document.visibilityState,
                  stack
                })
              })
            );
          } catch (e) {}
        }
        return undefined;
      }
      return origPause.apply(this, arguments);
    };

    function pickActiveVideo() {
      const videos = Array.from(document.querySelectorAll("video"));
      let best = null;
      let bestScore = -1;
      for (const v of videos) {
        const vw = Number(v.videoWidth) || 0;
        const vh = Number(v.videoHeight) || 0;
        if (vw <= 0 || vh <= 0) continue;
        const rect = v.getBoundingClientRect();
        const area = Math.max(rect.width * rect.height, 1);
        const playingBonus = !v.paused && !v.ended ? 1e9 : 0;
        const readyBonus = v.readyState >= 2 ? 1e6 : 0;
        const score = playingBonus + readyBonus + area;
        if (score > bestScore) {
          bestScore = score;
          best = v;
        }
      }
      return best;
    }

    window.addEventListener("dextop-pip-state", (ev) => {
      try {
        const raw = ev && ev.detail;
        const detail = typeof raw === "string" ? JSON.parse(raw) : raw;
        if (!detail || typeof detail !== "object") return;
        const nextActive = Boolean(detail.active);
        if (nextActive && !pipActive) {
          userPausedInPip = false;
          allowPauseUntil = 0;
          blockedLogCount = 0;
        }
        if (!nextActive) {
          userPausedInPip = false;
          allowPauseUntil = 0;
        }
        pipActive = nextActive;
      } catch (e) {}
    });

    window.addEventListener("dextop-pip-command", (ev) => {
      try {
        const raw = ev && ev.detail;
        const detail = typeof raw === "string" ? JSON.parse(raw) : raw;
        const cmd = detail && detail.command;
        const video = pickActiveVideo();
        if (cmd === "pause") {
          userPausedInPip = true;
          allowPauseUntil = Date.now() + 2500;
          if (video) {
            try {
              origPause.call(video);
            } catch (e) {}
          }
        } else if (cmd === "play") {
          userPausedInPip = false;
          allowPauseUntil = 0;
          if (video) {
            try {
              const p = video.play();
              if (p && typeof p.catch === "function") p.catch(() => {});
            } catch (e) {}
          }
        }
      } catch (e) {}
    });
  } catch (e) {
    // Non-fatal safeguard
  }
})();
