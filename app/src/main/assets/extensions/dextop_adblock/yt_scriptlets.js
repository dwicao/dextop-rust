// Executed in MAIN world at document_start on YouTube domains.
// Implements Brave / uBlock Origin style JSON pruning, property traps, and ad-skip fallback.
(function () {
  // Never install ad-pruning, JSON.parse hooks, MutationObservers, or
  // SponsorBlock intervals inside YouTube live-chat iframes.
  const initPath = (window.location.pathname || "").toLowerCase();
  if (
    initPath === "/live_chat" ||
    initPath.indexOf("/live_chat/") === 0 ||
    initPath === "/live_chat_replay" ||
    initPath.indexOf("/live_chat_replay/") === 0
  ) {
    return;
  }
  if (window.__dextopYtAdShieldInstalled) return;
  window.__dextopYtAdShieldInstalled = true;

  let shieldActive = true;

  function parseEventDetail(ev) {
    const raw = ev && ev.detail;
    if (!raw) return null;
    if (typeof raw === "string") {
      try {
        return JSON.parse(raw);
      } catch (e) {
        return null;
      }
    }
    if (typeof raw === "object") return raw;
    return null;
  }

  function dispatchBridgeEvent(name, payload) {
    try {
      window.dispatchEvent(
        new CustomEvent(name, {
          detail: JSON.stringify(payload)
        })
      );
    } catch (e) {}
  }

  const sbState = {
    enabled: true,
    videoId: "",
    confirmedVideoId: "",
    lastFetchAt: 0,
    fetchAttempts: 0,
    segments: [],
    skippedUuids: new Set(),
    mutedBySbUuid: "",
    wasMutedBeforeSb: false,
    poiShownVideoId: "",
    fullWarnedVideoId: "",
    renderedKey: "",
    toastTimeout: null
  };
  let refreshSbPolling = null;

  function releaseSbMute(videoEl) {
    if (!sbState.mutedBySbUuid) return;
    const { video } = videoEl ? { video: videoEl } : getActivePlayerAndVideo();
    if (video) {
      try {
        video.muted = sbState.wasMutedBeforeSb;
      } catch (e) {}
    }
    sbState.mutedBySbUuid = "";
    sbState.wasMutedBeforeSb = false;
  }

  const REAL_HIDDEN_SYM = Symbol.for("dextop.realHidden");

  function isPageActuallyHidden() {
    try {
      const fn = window[REAL_HIDDEN_SYM];
      if (typeof fn === "function") return Boolean(fn());
    } catch (e) {}
    return Boolean(document.hidden);
  }

  window.addEventListener("dextop-adshield-state", (ev) => {
    const detail = parseEventDetail(ev);
    if (!detail) return;
    if (typeof detail.enabled === "boolean") {
      shieldActive = detail.enabled;
      if (!shieldActive) {
        restoreAdVideoState(getActivePlayerAndVideo().video);
      }
    }
    if (typeof detail.sponsorBlockEnabled === "boolean") {
      sbState.enabled = detail.sponsorBlockEnabled;
      if (!sbState.enabled) {
        sbState.segments = [];
        sbState.renderedKey = "";
        releaseSbMute();
        clearSponsorBarMarkers();
      }
    }
    if (typeof refreshSbPolling === "function") {
      refreshSbPolling();
    }
    if (shieldActive && sbState.enabled && sbState.videoId && sbState.confirmedVideoId !== sbState.videoId) {
      sbState.fetchAttempts = 0;
      requestSponsorBlockSegments(true);
    }
  });

  const AD_KEYS = new Set([
    "adPlacements",
    "playerAds",
    "adSlots",
    "adBreakHeartbeatParams",
    "adBreakParams",
    "adInfoRenderer",
    "adSlotRenderer",
    "inFeedAdLayoutRenderer",
    "promotedSparklesWebRenderer",
    "promotedSparklesTextSearchRenderer",
    "promotedVideoRenderer",
    "displayAdRenderer",
    "compactPromotedVideoRenderer",
    "bannerPromoRenderer",
    "statementBannerRenderer",
    "brandVideoSingletonRenderer",
    "companionAdRenderer",
    "actionCompanionAdRenderer",
    "enforcementMessageViewModel",
    "upsellDialogRenderer"
  ]);

  function reportBlocked(label) {
    dispatchBridgeEvent("dextop-yt-ad-blocked", {
      host: label || "youtube-ad-scriptlet"
    });
  }

  // Live-chat continuation payloads (polled every ~1s on livestreams) never
  // contain ad keys; walking their whole tree on every poll saturates the
  // page main thread and starves the video player. Detect & skip them cheaply.
  function isLiveChatPayload(data) {
    if (!data || typeof data !== "object") return false;
    if (Object.prototype.hasOwnProperty.call(data, "liveChatContinuation")) return true;
    const cc = data.continuationContents;
    return !!(
      cc &&
      typeof cc === "object" &&
      Object.prototype.hasOwnProperty.call(cc, "liveChatContinuation")
    );
  }

  const PRUNE_GATE_KEYS = [
    "adPlacements",
    "playerAds",
    "adSlots",
    "contents",
    "onResponseReceivedActions",
    "playerResponse"
  ];

  function shouldPrunePayload(data) {
    if (!data || typeof data !== "object" || isLiveChatPayload(data)) return false;
    for (const key of PRUNE_GATE_KEYS) {
      if (Object.prototype.hasOwnProperty.call(data, key)) return true;
    }
    return false;
  }

  function canDeleteProp(obj, key) {
    try {
      const desc = Object.getOwnPropertyDescriptor(obj, key);
      return !desc || desc.configurable !== false;
    } catch (e) {
      return false;
    }
  }

  function canWriteProp(obj, key) {
    try {
      const desc = Object.getOwnPropertyDescriptor(obj, key);
      return !desc || (desc.writable === true && !Object.isFrozen(obj));
    } catch (e) {
      return false;
    }
  }

  function pruneAds(node, depth = 0, seen = null) {
    if (!shieldActive || !node || typeof node !== "object" || depth > 22) return 0;
    const visited = seen || (typeof WeakSet === "function" ? new WeakSet() : null);
    if (visited) {
      if (visited.has(node)) return 0;
      visited.add(node);
    }
    let removed = 0;

    if (Array.isArray(node)) {
      const canMutateArray = !Object.isFrozen(node) && !Object.isSealed(node);
      for (let i = node.length - 1; i >= 0; i--) {
        const item = node[i];
        if (item && typeof item === "object") {
          let isAdItem = false;
          for (const key of AD_KEYS) {
            if (Object.prototype.hasOwnProperty.call(item, key)) {
              const v = item[key];
              if (Array.isArray(v) ? v.length > 0 : Boolean(v)) {
                isAdItem = true;
                break;
              }
            }
          }
          if (isAdItem) {
            if (canMutateArray) {
              try {
                node.splice(i, 1);
                removed++;
              } catch (e) {}
            }
            continue;
          }
          removed += pruneAds(item, depth + 1, visited);
        }
      }
      return removed;
    }

    for (const key of Object.keys(node)) {
      if (AD_KEYS.has(key)) {
        if (Array.isArray(node[key])) {
          if (canWriteProp(node, key)) {
            if (node[key].length > 0) removed += node[key].length;
            try { node[key] = []; } catch (e) {}
          }
        } else if (canDeleteProp(node, key)) {
          try {
            delete node[key];
            removed++;
          } catch (e) {}
        }
      } else if (key === "playbackTracking" && node[key] && typeof node[key] === "object") {
        if (Object.prototype.hasOwnProperty.call(node[key], "ptrackingUrl") && canDeleteProp(node[key], "ptrackingUrl")) {
          try {
            delete node[key].ptrackingUrl;
            removed++;
          } catch (e) {}
        }
        if (Object.prototype.hasOwnProperty.call(node[key], "atrUrl") && canDeleteProp(node[key], "atrUrl")) {
          try {
            delete node[key].atrUrl;
            removed++;
          } catch (e) {}
        }
      } else if (key === "liveChatContinuation") {
        // Never recurse into live-chat subtrees (see isLiveChatPayload).
        continue;
      } else {
        removed += pruneAds(node[key], depth + 1, visited);
      }
    }
    return removed;
  }

  function safePruneAds(data, label) {
    try {
      if (pruneAds(data) > 0) reportBlocked(label);
    } catch (e) {}
  }

  // 1) Property traps for inline initial payloads (ytInitialPlayerResponse / ytInitialData)
  function trapGlobalObject(propName) {
    let internalValue = window[propName];
    if (internalValue && typeof internalValue === "object") {
      safePruneAds(internalValue, "youtube-initial-payload");
    }
    try {
      Object.defineProperty(window, propName, {
        configurable: true,
        enumerable: true,
        get() {
          return internalValue;
        },
        set(val) {
          if (shieldActive && val && typeof val === "object") {
            safePruneAds(val, "youtube-initial-payload");
          }
          internalValue = val;
        }
      });
    } catch (e) {}
  }

  trapGlobalObject("ytInitialPlayerResponse");
  trapGlobalObject("ytInitialData");

  // 2) JSON.parse hook (uBO json-prune equivalent for embedded & XHR JSON payloads)
  const origJsonParse = JSON.parse;
  JSON.parse = function (text, reviver) {
    const parsed = arguments.length > 1
      ? origJsonParse.call(this, text, reviver)
      : origJsonParse.call(this, text);
    if (shieldActive && shouldPrunePayload(parsed)) {
      safePruneAds(parsed, "youtube-json-parse");
    }
    return parsed;
  };

  // 3) Response.prototype.json hook for fetch() consumers. Gated the same way
  // as JSON.parse: previously this walked every fetch JSON tree unconditionally,
  // including the large live-chat continuation payloads polled constantly
  // during livestreams.
  if (typeof Response !== "undefined" && Response.prototype && Response.prototype.json) {
    const origResponseJson = Response.prototype.json;
    Response.prototype.json = function (...args) {
      return origResponseJson.apply(this, args).then((data) => {
        if (shieldActive && shouldPrunePayload(data)) {
          safePruneAds(data, "youtube-fetch-json");
        }
        return data;
      });
    };
  }

  // 4) Fallback DOM/Player ad-skip & anti-adblock popup guard
  // Full-document querySelector sweeps used to run on every mutation batch;
  // on a livestream (live-chat DOM churn) that alone could saturate the main
  // thread. Now: cached player lookup, and full scans are gated to either an
  // actually-showing ad or at most once every 2 seconds.
  let lastFullAdSweepAt = 0;
  let adMutedPrev = null;
  let adRatePrev = null;

  function restoreAdVideoState(video) {
    if (!video) return;
    if (adMutedPrev !== null) {
      video.muted = adMutedPrev;
      adMutedPrev = null;
    }
    if (adRatePrev !== null) {
      video.playbackRate = adRatePrev;
      adRatePrev = null;
    }
  }

  function sweepAdPlayerAndPopups() {
    if (!shieldActive || isPageActuallyHidden()) return;

    const { player, video } = getActivePlayerAndVideo();
    const adShowing = !!(
      player &&
      (player.classList.contains("ad-showing") || player.classList.contains("ad-interrupting"))
    );
    const now = Date.now();
    const fullScanDue = now - lastFullAdSweepAt >= 2000;
    if (!adShowing && !fullScanDue) return;
    if (fullScanDue) lastFullAdSweepAt = now;

    const skipSelectors = [
      ".ytp-skip-ad-button",
      ".ytp-ad-skip-button",
      ".ytp-ad-skip-button-modern",
      ".ytp-ad-overlay-close-button"
    ];
    for (const sel of skipSelectors) {
      const btn = document.querySelector(sel);
      if (btn) {
        btn.click();
        reportBlocked("youtube-ad-skip");
      }
    }

    if (adShowing && video) {
      if (adMutedPrev === null) adMutedPrev = video.muted;
      if (!video.muted) video.muted = true;
      if (Number.isFinite(video.duration) && video.duration > 0 && video.currentTime < video.duration - 0.1) {
        video.currentTime = video.duration;
        reportBlocked("youtube-ad-fastskip");
      } else {
        if (adRatePrev === null) adRatePrev = video.playbackRate;
        video.playbackRate = 16;
      }
    } else if (!adShowing && video) {
      restoreAdVideoState(video);
    }

    const enforcement = document.querySelector("ytd-enforcement-message-view-model");
    if (enforcement) {
      const dialog = enforcement.closest("tp-yt-paper-dialog");
      if (dialog) dialog.remove();
      if (video && video.paused) {
        video.play().catch(() => {});
      }
      reportBlocked("youtube-anti-adblock");
    }
  }

  // 5) SponsorBlock integration (auto-skip sponsor, selfpromo, interaction, intro, outro, music_offtopic)
  // The player element survives SPA navigations on YouTube, so cache the
  // lookups (validated with isConnected) instead of re-running four
  // document-wide querySelectors every 250ms sweep / mutation batch.
  let cachedPlayerEl = null;
  let cachedVideoEl = null;

  function getActivePlayerAndVideo() {
    if (cachedPlayerEl && cachedPlayerEl.isConnected) {
      let video = null;
      if (cachedVideoEl && cachedVideoEl.isConnected && cachedPlayerEl.contains(cachedVideoEl)) {
        video = cachedVideoEl;
      } else {
        video =
          cachedPlayerEl.querySelector("video.html5-main-video") ||
          cachedPlayerEl.querySelector("video");
        if (video) cachedVideoEl = video;
      }
      if (video) return { player: cachedPlayerEl, video };
      // Player shell without a video (still initializing): fall through to
      // the document-level lookups below for parity with the old behavior.
    }
    const player =
      (cachedPlayerEl && cachedPlayerEl.isConnected ? cachedPlayerEl : null) ||
      document.querySelector("#movie_player") ||
      document.querySelector(".html5-video-player");
    const video =
      (player && player.querySelector("video.html5-main-video")) ||
      (player && player.querySelector("video")) ||
      document.querySelector("video.html5-main-video") ||
      document.querySelector("video");
    if (player && player.isConnected) cachedPlayerEl = player;
    if (video && video.isConnected) cachedVideoEl = video;
    return { player, video };
  }

  const SB_RETRY_BACKOFF_MS = [0, 1500, 3000, 6000, 12000];
  const SB_MAX_FETCH_ATTEMPTS = 5;

  function requestSponsorBlockSegments(force) {
    if (!shieldActive || !sbState.enabled || !sbState.videoId) return;
    if (!force && sbState.confirmedVideoId === sbState.videoId) return;
    const now = Date.now();
    if (!force) {
      if (sbState.fetchAttempts >= SB_MAX_FETCH_ATTEMPTS) return;
      const delay = SB_RETRY_BACKOFF_MS[Math.min(sbState.fetchAttempts, SB_RETRY_BACKOFF_MS.length - 1)] || 12000;
      if (sbState.fetchAttempts > 0 && now - sbState.lastFetchAt < delay) return;
    }
    sbState.lastFetchAt = now;
    sbState.fetchAttempts += 1;
    dispatchBridgeEvent("dextop-sb-fetch", { videoId: sbState.videoId });
  }

  window.addEventListener("dextop-sb-segments", (ev) => {
    const detail = parseEventDetail(ev);
    if (!detail || !detail.videoId) return;
    const currentUrlVid = extractYoutubeVideoId(window.location.href);
    if (!sbState.videoId && currentUrlVid === detail.videoId) {
      sbState.videoId = currentUrlVid;
    }
    if (detail.videoId !== sbState.videoId) return;
    if (detail.enabled === false) {
      sbState.enabled = false;
      sbState.confirmedVideoId = detail.videoId;
      sbState.segments = [];
      sbState.renderedKey = "";
      releaseSbMute();
      clearSponsorBarMarkers();
      return;
    }
    if (detail.ok === false) {
      // Transient error / native bridge not ready: keep confirmedVideoId empty so
      // sweepSponsorBlockPlayback retries with bounded exponential backoff.
      return;
    }
    sbState.confirmedVideoId = detail.videoId;
    sbState.enabled = true;
    sbState.segments = Array.isArray(detail.segments) ? detail.segments : [];
    sbState.skippedUuids.clear();
    sbState.poiShownVideoId = "";
    sbState.fullWarnedVideoId = "";
    sbState.renderedKey = "";
    releaseSbMute();
    renderSponsorBarMarkers(true);
    sweepSponsorBlockPlayback();
  });

  function extractYoutubeVideoId(rawUrl) {
    try {
      const u = new URL(rawUrl || window.location.href);
      const v = u.searchParams.get("v");
      if (v && /^[a-zA-Z0-9_-]{11}$/.test(v)) return v;
      const m = u.pathname.match(/^\/(shorts|embed|live|v)\/([a-zA-Z0-9_-]{11})/);
      if (m) return m[2];
    } catch (e) {}
    return "";
  }

  function formatSbTime(sec) {
    const total = Math.max(0, Math.floor(sec));
    const m = Math.floor(total / 60);
    const s = total % 60;
    return `${m}:${s < 10 ? "0" : ""}${s}`;
  }

  function sbCategoryLabel(cat, seg) {
    if (seg && typeof seg.label === "string" && seg.label) return seg.label;
    const map = {
      sponsor: "Sponsor",
      selfpromo: "Unpaid/Self Promotion",
      interaction: "Interaction Reminder",
      intro: "Intermission/Intro Animation",
      outro: "Endcards/Credits",
      music_offtopic: "Non-Music Section",
      preview: "Preview/Recap",
      filler: "Filler Tangent/Jokes",
      poi_highlight: "Highlight"
    };
    return map[cat] || "Sponsor Segment";
  }

  function sbCategoryColor(cat, seg) {
    if (seg && typeof seg.color === "string" && seg.color) return seg.color;
    const map = {
      sponsor: "#00D400",
      selfpromo: "#FFFF00",
      interaction: "#CC00FF",
      intro: "#00FFFF",
      outro: "#0202ED",
      music_offtopic: "#FF9900",
      preview: "#008FD6",
      filler: "#7300FF",
      poi_highlight: "#FF1684"
    };
    return map[cat] || "#00D400";
  }

  function showSponsorToast(text, options) {
    const opts = options || {};
    const accent = opts.color || "#00D400";
    const durationMs = opts.durationMs || (opts.actionLabel ? 5200 : 3200);
    const player =
      document.querySelector("#movie_player") ||
      document.querySelector(".html5-video-player");
    const container = player || document.body || document.documentElement;
    if (!container) return;
    let pill = document.getElementById("dextop-sb-toast");
    if (!pill) {
      pill = document.createElement("div");
      pill.id = "dextop-sb-toast";
      pill.style.cssText = [
        player ? "position:absolute" : "position:fixed",
        "top:14px",
        "right:14px",
        "z-index:2147483647",
        "display:flex",
        "align-items:center",
        "gap:8px",
        "background:rgba(15,23,42,0.92)",
        "color:#f8fafc",
        `border:1px solid ${accent}`,
        "border-radius:999px",
        "padding:6px 12px",
        "font-size:12px",
        "font-family:system-ui,-apple-system,sans-serif",
        "font-weight:600",
        "box-shadow:0 4px 12px rgba(0,0,0,0.35)",
        "transition:opacity 0.25s ease"
      ].join(";");
      container.appendChild(pill);
    } else if (pill.parentNode !== container) {
      pill.style.position = player ? "absolute" : "fixed";
      container.appendChild(pill);
    }
    pill.style.borderColor = accent;
    pill.style.pointerEvents = opts.actionLabel && typeof opts.onAction === "function" ? "auto" : "none";
    pill.textContent = "";
    const labelEl = document.createElement("span");
    labelEl.textContent = text;
    pill.appendChild(labelEl);
    if (opts.actionLabel && typeof opts.onAction === "function") {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.textContent = opts.actionLabel;
      btn.style.cssText = [
        "background:rgba(255,255,255,0.16)",
        "color:#ffffff",
        "border:1px solid rgba(255,255,255,0.28)",
        "border-radius:999px",
        "padding:2px 8px",
        "font-size:11px",
        "font-weight:700",
        "cursor:pointer"
      ].join(";");
      btn.addEventListener("click", (ev) => {
        ev.stopPropagation();
        ev.preventDefault();
        try {
          opts.onAction();
        } catch (e) {}
        pill.style.opacity = "0";
        pill.style.pointerEvents = "none";
      });
      pill.appendChild(btn);
    }
    pill.style.opacity = "1";
    clearTimeout(sbState.toastTimeout);
    sbState.toastTimeout = setTimeout(() => {
      if (pill) {
        pill.style.opacity = "0";
        pill.style.pointerEvents = "none";
      }
    }, durationMs);
  }

  function clearSponsorBarMarkers() {
    document.querySelectorAll("#dextop-sb-previewbar, .dextop-sb-marker").forEach((el) => el.remove());
    sbState.renderedKey = "";
  }

  function getProgressBarElement() {
    // Anchor on the full-width timeline bar (.ytp-progress-bar), NOT .ytp-progress-list
    // (which lives inside each chapter box on chaptered videos and shrinks to chapter 1
    // or gets scaled/rebuilt when playback starts).
    return (
      document.querySelector("#movie_player .ytp-progress-bar") ||
      document.querySelector(".html5-video-player .ytp-progress-bar") ||
      document.querySelector(".ytp-progress-bar") ||
      document.querySelector(".ytp-progress-bar-container") ||
      document.querySelector(".ytPlayerProgressBarHost") ||
      document.querySelector(".progress-bar-line") ||
      document.querySelector(".progress-bar-background") ||
      document.querySelector("ytm-progress-bar")
    );
  }

  function renderSponsorBarMarkers(force) {
    if (!shieldActive || !sbState.enabled || sbState.segments.length === 0) {
      clearSponsorBarMarkers();
      return;
    }
    const bar = getProgressBarElement();
    const { video } = getActivePlayerAndVideo();
    if (!bar || !video || !Number.isFinite(video.duration) || video.duration <= 0) return;

    const dur = video.duration;
    const renderKey = `${sbState.videoId}|${dur.toFixed(1)}|${sbState.segments.length}`;
    const existing = bar.querySelector("#dextop-sb-previewbar");
    if (
      !force &&
      existing &&
      existing.parentNode === bar &&
      existing.childNodes.length > 0 &&
      sbState.renderedKey === renderKey
    ) {
      return;
    }

    clearSponsorBarMarkers();
    try {
      if (window.getComputedStyle(bar).position === "static") {
        bar.style.position = "relative";
      }
    } catch (e) {}

    // Hit-target containers (e.g. .ytPlayerProgressBarHost / padded bars) can be taller
    // than the visible track; center a crisp 5px strip inside those instead of filling them.
    const barHeight = Number(bar.offsetHeight) || 0;
    const verticalStyle =
      barHeight > 10
        ? ["top:50%", "height:5px", "transform:translateY(-50%)"]
        : ["top:0", "bottom:0", "height:100%", "min-height:3px"];

    const list = document.createElement("ul");
    list.id = "dextop-sb-previewbar";
    list.style.cssText = [
      "position:absolute",
      "left:0",
      "right:0",
      "width:100%",
      ...verticalStyle,
      "margin:0",
      "padding:0",
      "list-style:none",
      "pointer-events:none",
      "z-index:41",
      "overflow:visible"
    ].join(";");

    for (const seg of sbState.segments) {
      if (!seg || !Array.isArray(seg.segment) || seg.segment.length < 2) continue;
      const actionType = seg.actionType || "skip";
      if (actionType === "full") continue;
      const start = Math.max(0, Math.min(dur, Number(seg.segment[0]) || 0));
      const end = Math.max(start, Math.min(dur, Number(seg.segment[1]) || 0));
      const color = sbCategoryColor(seg.category, seg);
      const label = sbCategoryLabel(seg.category, seg);
      const uuid = seg.UUID || seg.uuid || `${actionType}-${start}-${end}`;
      const marker = document.createElement("li");
      marker.className = "dextop-sb-marker";
      marker.setAttribute("data-sb-uuid", String(uuid));

      if (actionType === "poi") {
        const leftPct = (start / dur) * 100;
        marker.title = `${label} (${formatSbTime(start)})`;
        marker.style.cssText = [
          "position:absolute",
          "top:50%",
          `left:${leftPct.toFixed(3)}%`,
          "width:8px",
          "height:8px",
          "transform:translate(-50%,-50%)",
          "border-radius:50%",
          `background:${color}`,
          "border:1px solid rgba(0,0,0,0.55)",
          "opacity:0.95",
          "pointer-events:none"
        ].join(";");
      } else {
        if (end <= start) continue;
        const leftPct = (start / dur) * 100;
        const widthPct = Math.max(0.35, ((end - start) / dur) * 100);
        marker.title = `${label}${actionType === "mute" ? " [Mute]" : ""} (${formatSbTime(start)} - ${formatSbTime(end)})`;
        marker.style.cssText = [
          "position:absolute",
          "top:0",
          "bottom:0",
          "height:100%",
          "min-width:3px",
          `left:${leftPct.toFixed(3)}%`,
          `width:${widthPct.toFixed(3)}%`,
          `background:${color}`,
          `opacity:${actionType === "mute" ? "0.72" : "0.90"}`,
          "border-radius:1px",
          "pointer-events:none"
        ].join(";");
      }
      list.appendChild(marker);
    }

    if (list.childNodes.length > 0) {
      bar.appendChild(list);
      sbState.renderedKey = renderKey;
    }
  }

  let lastSbHref = "";

  function checkSponsorBlockVideoChange() {
    // Called every 350ms; the video id is derived purely from the href, so
    // skip the URL parse entirely when the href has not changed.
    const href = window.location.href;
    if (href === lastSbHref) return;
    lastSbHref = href;
    const vid = extractYoutubeVideoId(href);
    if (!vid) {
      if (sbState.videoId) {
        sbState.videoId = "";
        sbState.confirmedVideoId = "";
        sbState.lastFetchAt = 0;
        sbState.fetchAttempts = 0;
        sbState.segments = [];
        sbState.skippedUuids.clear();
        sbState.poiShownVideoId = "";
        sbState.fullWarnedVideoId = "";
        releaseSbMute();
        clearSponsorBarMarkers();
      }
      return;
    }
    if (vid !== sbState.videoId) {
      sbState.videoId = vid;
      sbState.confirmedVideoId = "";
      sbState.lastFetchAt = 0;
      sbState.fetchAttempts = 0;
      sbState.segments = [];
      sbState.skippedUuids.clear();
      sbState.poiShownVideoId = "";
      sbState.fullWarnedVideoId = "";
      releaseSbMute();
      clearSponsorBarMarkers();
      requestSponsorBlockSegments(true);
      requestYtEnhancements(vid);
    }
  }

  let ytEnhanceVideoId = "";
  let ytRydVotes = null;
  let ytDeArrowTitle = "";

  function requestYtEnhancements(vid) {
    if (!vid || vid === ytEnhanceVideoId) return;
    ytEnhanceVideoId = vid;
    ytRydVotes = null;
    ytDeArrowTitle = "";
    dispatchBridgeEvent("dextop-ryd-fetch", { videoId: vid });
    dispatchBridgeEvent("dextop-dearrow-fetch", { videoId: vid });
  }

  function applyRydOverlay() {
    if (!ytRydVotes || ytEnhanceVideoId !== sbState.videoId) return;
    const dislikeBtn =
      document.querySelector("dislike-button-view-model button") ||
      document.querySelector("#segmented-dislike-button button") ||
      document.querySelector("button[aria-label*='dislike' i]");
    if (!dislikeBtn) return;
    let label = dislikeBtn.querySelector("[data-dextop-ryd-count]");
    if (!label) {
      label = document.createElement("span");
      label.setAttribute("data-dextop-ryd-count", "1");
      label.style.cssText = "margin-left:5px;font-size:12px;font-weight:500;opacity:0.9;";
      dislikeBtn.appendChild(label);
    }
    label.textContent = String(ytRydVotes.dislikes_label || ytRydVotes.dislikes || "");

    const total = Number(ytRydVotes.likes || 0) + Number(ytRydVotes.dislikes || 0);
    if (total > 0) {
      const container = dislikeBtn.closest("#top-level-buttons-computed, ytd-segmented-like-dislike-button-renderer, segmented-like-dislike-button-view-model");
      if (container) {
        let bar = container.querySelector("[data-dextop-ryd-bar]");
        if (!bar) {
          bar = document.createElement("div");
          bar.setAttribute("data-dextop-ryd-bar", "1");
          bar.style.cssText = "position:relative;height:2px;width:100%;background:rgba(128,128,128,0.35);border-radius:2px;margin-top:2px;overflow:hidden;";
          const fill = document.createElement("div");
          fill.setAttribute("data-dextop-ryd-fill", "1");
          fill.style.cssText = "height:100%;background:currentColor;opacity:0.85;";
          bar.appendChild(fill);
          container.appendChild(bar);
        }
        const pct = Math.max(0, Math.min(100, (Number(ytRydVotes.likes || 0) / total) * 100));
        const fillEl = bar.querySelector("[data-dextop-ryd-fill]");
        if (fillEl) fillEl.style.width = `${pct.toFixed(1)}%`;
      }
    }
  }

  function applyDeArrowTitle() {
    if (!ytDeArrowTitle || ytEnhanceVideoId !== sbState.videoId) return;
    const h1 =
      document.querySelector("ytd-watch-metadata h1 yt-formatted-string") ||
      document.querySelector("#title h1 yt-formatted-string") ||
      document.querySelector("h1.slim-video-information-title");
    if (!h1) return;
    if (!h1.getAttribute("data-dextop-orig-title")) {
      h1.setAttribute("data-dextop-orig-title", h1.textContent || "");
      h1.setAttribute("title", `Original: ${h1.textContent || ""}`);
    }
    if (h1.textContent !== ytDeArrowTitle) {
      h1.textContent = ytDeArrowTitle;
    }
  }

  window.addEventListener("dextop-ryd-result", (ev) => {
    const detail = parseEventDetail(ev);
    if (!detail || !detail.ok || !detail.votes || detail.videoId !== sbState.videoId) return;
    ytRydVotes = detail.votes;
    setTimeout(applyRydOverlay, 400);
    setTimeout(applyRydOverlay, 1600);
  });

  window.addEventListener("dextop-dearrow-result", (ev) => {
    const detail = parseEventDetail(ev);
    const title = detail && detail.branding && detail.branding.title;
    if (!detail || !detail.ok || !title || detail.videoId !== sbState.videoId) return;
    ytDeArrowTitle = String(title).trim();
    if (ytDeArrowTitle) {
      setTimeout(applyDeArrowTitle, 400);
      setTimeout(applyDeArrowTitle, 1600);
    }
  });

  function sweepSponsorBlockPlayback() {
    if (isPageActuallyHidden()) return;
    checkSponsorBlockVideoChange();
    if (!shieldActive || !sbState.enabled || !sbState.videoId) return;

    if (sbState.confirmedVideoId !== sbState.videoId) {
      requestSponsorBlockSegments(false);
    }
    if (sbState.segments.length === 0) return;

    const { player, video } = getActivePlayerAndVideo();
    if (player && (player.classList.contains("ad-showing") || player.classList.contains("ad-interrupting"))) {
      releaseSbMute(video);
      return;
    }

    if (!video || !Number.isFinite(video.duration) || video.duration <= 0) return;

    const bar = getProgressBarElement();
    const existingBar = bar && bar.querySelector("#dextop-sb-previewbar");
    if (bar && (!existingBar || existingBar.parentNode !== bar)) {
      renderSponsorBarMarkers(true);
    }

    const now = video.currentTime;
    let activeMuteSeg = null;

    for (const seg of sbState.segments) {
      if (!seg || !Array.isArray(seg.segment) || seg.segment.length < 2) continue;
      const actionType = seg.actionType || "skip";
      const start = Number(seg.segment[0]) || 0;
      const end = Number(seg.segment[1]) || 0;
      const uuid = seg.UUID || seg.uuid || `${actionType}-${start}-${end}`;
      const label = sbCategoryLabel(seg.category, seg);
      const color = sbCategoryColor(seg.category, seg);

      if (actionType === "full") {
        if (sbState.fullWarnedVideoId !== sbState.videoId) {
          sbState.fullWarnedVideoId = sbState.videoId;
          showSponsorToast(`SponsorBlock • Full-Video ${label}`, { color, durationMs: 4200 });
        }
        continue;
      }

      if (actionType === "poi") {
        if (sbState.poiShownVideoId !== sbState.videoId && start > 1 && now < start - 1) {
          sbState.poiShownVideoId = sbState.videoId;
          showSponsorToast(`SponsorBlock • Highlight at ${formatSbTime(start)}`, {
            color,
            actionLabel: "Jump",
            durationMs: 7000,
            onAction: () => {
              const target = Math.min(start, Math.max(0, video.duration - 0.1));
              video.currentTime = target;
            }
          });
        }
        continue;
      }

      if (actionType === "mute") {
        if (end - start >= 0.3 && now >= start && now < end - 0.1) {
          activeMuteSeg = { uuid, label, color, start, end };
        }
        continue;
      }

      // actionType === "skip"
      if (end - start < 0.5) continue;
      if (now >= start && now < end - 0.35 && !sbState.skippedUuids.has(uuid)) {
        sbState.skippedUuids.add(uuid);
        const target = Math.min(end, Math.max(0, video.duration - 0.05));
        if (Math.abs(video.currentTime - target) > 0.25) {
          video.currentTime = target;
        }
        showSponsorToast(
          `AdShield • Skipped ${label} (${formatSbTime(start)} → ${formatSbTime(end)})`,
          {
            color,
            actionLabel: "Undo",
            durationMs: 5200,
            onAction: () => {
              video.currentTime = Math.max(0, start);
            }
          }
        );
        reportBlocked(`sponsorblock:${seg.category || "sponsor"}`);
        break;
      }
    }

    if (activeMuteSeg) {
      if (sbState.mutedBySbUuid !== activeMuteSeg.uuid) {
        if (!sbState.mutedBySbUuid) {
          sbState.wasMutedBeforeSb = Boolean(video.muted);
        }
        sbState.mutedBySbUuid = activeMuteSeg.uuid;
        video.muted = true;
        showSponsorToast(
          `AdShield • Muted ${activeMuteSeg.label} (${formatSbTime(activeMuteSeg.start)} → ${formatSbTime(activeMuteSeg.end)})`,
          { color: activeMuteSeg.color, durationMs: 3200 }
        );
        reportBlocked(`sponsorblock-mute:${activeMuteSeg.label}`);
      }
    } else if (sbState.mutedBySbUuid) {
      releaseSbMute(video);
    }
  }

  const startObserver = () => {
    const root = document.documentElement;
    if (!root) return;
    let adSweepTimer = null;
    let cachedChatEl = null;
    let nextChatLookupAt = 0;
    const scheduleAdSweep = () => {
      if (adSweepTimer !== null) return;
      adSweepTimer = setTimeout(() => {
        adSweepTimer = null;
        sweepAdPlayerAndPopups();
      }, 300);
    };
    const getChatContainer = () => {
      if (cachedChatEl && cachedChatEl.isConnected) return cachedChatEl;
      const now = Date.now();
      if (now < nextChatLookupAt) return null;
      cachedChatEl =
        document.querySelector("yt-live-chat-renderer") || document.querySelector("#live-chat");
      if (!cachedChatEl) {
        nextChatLookupAt = now + 5000;
      }
      return cachedChatEl;
    };
    const obs = new MutationObserver((records) => {
      if (isPageActuallyHidden()) return;
      // Huge mutation bursts on livestreams come from live-chat/comment floods;
      // defer to the throttled sweep instead of calling contains() hundreds of times.
      if (records.length > 50) {
        scheduleAdSweep();
        return;
      }
      // Ignore live-chat churn entirely and attribute changes outside the
      // player: neither can introduce an ad-skip button / enforcement popup,
      // and on a busy livestream those mutations arrive constantly.
      const chat = getChatContainer();
      const player = cachedPlayerEl && cachedPlayerEl.isConnected ? cachedPlayerEl : null;
      for (const rec of records) {
        const target = rec.target;
        if (!target || target.nodeType !== 1) continue;
        if (chat && chat.contains(target)) continue;
        if (rec.type === "attributes") {
          if (player && (target === player || player.contains(target))) {
            scheduleAdSweep();
            return;
          }
          continue;
        }
        scheduleAdSweep();
        return;
      }
    });
    obs.observe(root, { childList: true, subtree: true, attributes: true, attributeFilter: ["class"] });
    const clearDomRefs = () => {
      if (cachedVideoEl && (adMutedPrev !== null || adRatePrev !== null)) {
        restoreAdVideoState(cachedVideoEl);
      }
      cachedChatEl = null;
      nextChatLookupAt = 0;
      cachedPlayerEl = null;
      cachedVideoEl = null;
    };
    window.addEventListener("yt-navigate-finish", () => {
      clearDomRefs();
      checkSponsorBlockVideoChange();
      renderSponsorBarMarkers(false);
    });
    window.addEventListener("yt-player-updated", () => {
      clearDomRefs();
      renderSponsorBarMarkers(false);
    });
    window.addEventListener("yt-page-data-updated", () => {
      checkSponsorBlockVideoChange();
      renderSponsorBarMarkers(false);
    });
    window.addEventListener("resize", () => renderSponsorBarMarkers(false));
    window.addEventListener("popstate", () => {
      clearDomRefs();
      checkSponsorBlockVideoChange();
    });
    window.addEventListener("pagehide", (ev) => {
      restoreAdVideoState(getActivePlayerAndVideo().video);
      clearDomRefs();
      releaseSbMute();
      if (adSweepTimer !== null) {
        clearTimeout(adSweepTimer);
        adSweepTimer = null;
      }
      if (sbIntervalId !== null) {
        clearInterval(sbIntervalId);
        sbIntervalId = null;
      }
      if (!ev || !ev.persisted) {
        try {
          obs.disconnect();
        } catch (e) {}
      }
    });
    document.addEventListener("loadedmetadata", () => renderSponsorBarMarkers(false), true);
    document.addEventListener("loadeddata", () => renderSponsorBarMarkers(false), true);
    document.addEventListener("durationchange", () => renderSponsorBarMarkers(false), true);
    document.addEventListener("play", () => renderSponsorBarMarkers(false), true);
    document.addEventListener("playing", () => renderSponsorBarMarkers(false), true);
    document.addEventListener("seeked", () => renderSponsorBarMarkers(false), true);
    // Only poll SponsorBlock in the top frame when actively watching a video.
    let sbIntervalId = null;
    const syncSbPolling = () => {
      const p = window.location.pathname || "";
      const want =
        window === window.top &&
        !isPageActuallyHidden() &&
        sbState.enabled &&
        (p === "/watch" || p === "/live" || p.indexOf("/live/") === 0 || p.indexOf("/shorts/") === 0);
      if (want && sbIntervalId === null) {
        sbIntervalId = setInterval(sweepSponsorBlockPlayback, 350);
      } else if (!want && sbIntervalId !== null) {
        clearInterval(sbIntervalId);
        sbIntervalId = null;
      }
    };
    refreshSbPolling = syncSbPolling;
    window.addEventListener("pageshow", () => {
      syncSbPolling();
      checkSponsorBlockVideoChange();
    });
    window.addEventListener("yt-navigate-finish", syncSbPolling);
    window.addEventListener("popstate", syncSbPolling);
    window.addEventListener("dextop-visibility-change", syncSbPolling);
    document.addEventListener("visibilitychange", syncSbPolling);
    checkSponsorBlockVideoChange();
    syncSbPolling();
  };

  if (document.documentElement) {
    startObserver();
  } else {
    document.addEventListener("DOMContentLoaded", startObserver, { once: true });
  }
})();
