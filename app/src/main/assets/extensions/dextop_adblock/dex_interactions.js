// Captures mouse middle-click (wheel click) and Ctrl/Cmd+Click on links to open them in new tabs.
(function () {
  if (window.__dextopInteractionsInstalled) return;
  window.__dextopInteractionsInstalled = true;

  function findLinkFromEvent(ev) {
    if (typeof ev.composedPath === "function") {
      const path = ev.composedPath();
      for (let i = 0; i < path.length; i++) {
        const node = path[i];
        if (
          node &&
          node.nodeType === 1 &&
          (String(node.tagName || "").toUpperCase() === "A" || String(node.tagName || "").toUpperCase() === "AREA") &&
          node.href
        ) {
          return node;
        }
      }
    }
    const target = ev.target;
    if (target && typeof target.closest === "function") {
      return target.closest("a[href], area[href]");
    }
    return null;
  }

  function extractHttpUrl(link) {
    if (!link) return "";
    const href = typeof link.href === "string" ? link.href : (link.href && link.href.baseVal) || "";
    if (!href) return "";
    if (!/^https?:\/\//i.test(href)) return "";
    return href;
  }

  function isEditableTarget(ev) {
    const checkNode = (t) => {
      if (!t || t.nodeType !== 1) return false;
      if (t.isContentEditable) return true;
      const tag = String(t.tagName || "").toUpperCase();
      return tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT";
    };
    if (ev && typeof ev.composedPath === "function") {
      const path = ev.composedPath();
      for (let i = 0; i < path.length; i++) {
        if (checkNode(path[i])) return true;
      }
    }
    return checkNode(ev && ev.target);
  }

  function openLinkInNewTab(ev) {
    if (!ev || !ev.isTrusted || ev.defaultPrevented || isEditableTarget(ev)) return false;
    const link = findLinkFromEvent(ev);
    const url = extractHttpUrl(link);
    if (!url) return false;
    ev.preventDefault();
    ev.stopPropagation();
    try {
      browser.runtime
        .sendMessage({
          type: "openInNewTab",
          url,
          active: Boolean(ev.shiftKey)
        })
        .catch(() => {});
    } catch (e) {}
    return true;
  }

  // Prevent middle-click autoscroll hijack when middle-clicking directly on a link
  document.addEventListener(
    "mousedown",
    (ev) => {
      if (!ev || !ev.isTrusted || ev.button !== 1 || isEditableTarget(ev)) return;
      const link = findLinkFromEvent(ev);
      if (extractHttpUrl(link)) {
        ev.preventDefault();
      }
    },
    false
  );

  // Mouse wheel click (middle button) in bubble phase so web apps can handle clicks first
  document.addEventListener(
    "auxclick",
    (ev) => {
      if (ev.button === 1) {
        openLinkInNewTab(ev);
      }
    },
    false
  );

  // Ctrl + Left Click (or Meta + Left Click)
  document.addEventListener(
    "click",
    (ev) => {
      if (ev.button === 0 && (ev.ctrlKey || ev.metaKey) && !ev.altKey) {
        openLinkInNewTab(ev);
      }
    },
    false
  );
})();
