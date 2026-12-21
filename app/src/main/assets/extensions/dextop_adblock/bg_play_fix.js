// Executed in MAIN world at document_start on video platforms.
// Mirrors Mozilla's official Video Background Play Fix so minimizing the app,
// switching tabs, or locking the screen does not let page scripts pause audio/video.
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

    const stopVisibility = (ev) => {
      try {
        ev.stopImmediatePropagation();
      } catch (e) {}
    };

    for (const evt of ["visibilitychange", "webkitvisibilitychange", "mozvisibilitychange"]) {
      window.addEventListener(evt, stopVisibility, true);
      document.addEventListener(evt, stopVisibility, true);
    }
  } catch (e) {
    // Non-fatal safeguard
  }
})();
