// Fast EasyList / Adblock Plus filter engine for Dextop Browser WebExtension.
// Consumes compact TSV rules compiled in Kotlin by AbpFilterEngine.
(function (root) {
  const TYPE_SCRIPT = 1 << 0;
  const TYPE_IMAGE = 1 << 1;
  const TYPE_STYLESHEET = 1 << 2;
  const TYPE_XHR = 1 << 3;
  const TYPE_SUBDOCUMENT = 1 << 4;
  const TYPE_FONT = 1 << 5;
  const TYPE_MEDIA = 1 << 6;
  const TYPE_WEBSOCKET = 1 << 7;
  const TYPE_PING = 1 << 8;
  const TYPE_DOCUMENT = 1 << 9;
  const TYPE_OTHER = 1 << 10;
  const TYPE_POPUP = 1 << 11;

  const NON_POPUP_MASK =
    TYPE_SCRIPT |
    TYPE_IMAGE |
    TYPE_STYLESHEET |
    TYPE_XHR |
    TYPE_SUBDOCUMENT |
    TYPE_FONT |
    TYPE_MEDIA |
    TYPE_WEBSOCKET |
    TYPE_PING |
    TYPE_DOCUMENT |
    TYPE_OTHER;

  const TWO_LEVEL_TLDS = new Set([
    "co",
    "com",
    "org",
    "net",
    "ac",
    "go",
    "sch",
    "or",
    "my",
    "edu",
    "gov",
    "web",
    "biz"
  ]);

  const TOKEN_RE = /[a-z0-9]{3,}/g;
  const SHARED_CHECKED_TOKENS = new Set();
  const EMPTY_MATCH_SET = new Set();
  const MAX_DECISION_CACHE = 1024;
  const MAX_CACHE_URL_LEN = 384;

  function mapResourceTypeBit(typeStr) {
    switch (typeStr) {
      case "script":
        return TYPE_SCRIPT;
      case "image":
      case "imageset":
        return TYPE_IMAGE;
      case "stylesheet":
        return TYPE_STYLESHEET;
      case "xmlhttprequest":
      case "fetch":
        return TYPE_XHR;
      case "sub_frame":
        return TYPE_SUBDOCUMENT;
      case "font":
        return TYPE_FONT;
      case "media":
        return TYPE_MEDIA;
      case "websocket":
        return TYPE_WEBSOCKET;
      case "ping":
      case "beacon":
        return TYPE_PING;
      case "main_frame":
        return TYPE_DOCUMENT;
      default:
        return TYPE_OTHER;
    }
  }

  function getBaseDomain(host) {
    if (!host) return "";
    const lastDot = host.lastIndexOf(".");
    if (lastDot <= 0) return host;
    const prevDot = host.lastIndexOf(".", lastDot - 1);
    if (prevDot === -1) return host;
    const sldStart = prevDot + 1;
    const tld = host.slice(lastDot + 1);
    if (tld.length === 2 && TWO_LEVEL_TLDS.has(host.slice(sldStart, lastDot))) {
      const prev2Dot = host.lastIndexOf(".", prevDot - 1);
      return prev2Dot === -1 ? host : host.slice(prev2Dot + 1);
    }
    return host.slice(sldStart);
  }

  function hostMatchesPatternSet(host, domainSet) {
    if (!host || !domainSet || domainSet.size === 0) return false;
    let candidate = host;
    while (candidate) {
      if (domainSet.has(candidate)) return true;
      const dot = candidate.indexOf(".");
      if (dot > 0) {
        const wild = candidate.slice(0, dot) + ".*";
        if (domainSet.has(wild)) return true;
      }
      if (dot === -1) break;
      candidate = candidate.slice(dot + 1);
    }
    return false;
  }

  function parseDomainField(raw) {
    if (!raw) return null;
    return new Set(raw.split("|").filter(Boolean));
  }

  function compileAbpPatternToRegex(pattern, isRegex) {
    if (isRegex) {
      return new RegExp(pattern, "i");
    }
    let anchorDomain = false;
    let anchorStart = false;
    let anchorEnd = false;
    let body = pattern;

    if (body.startsWith("||")) {
      anchorDomain = true;
      body = body.slice(2);
    } else if (body.startsWith("|")) {
      anchorStart = true;
      body = body.slice(1);
    }
    if (body.endsWith("|")) {
      anchorEnd = true;
      body = body.slice(0, -1);
    }

    let regexStr = "";
    for (let i = 0; i < body.length; i++) {
      const ch = body[i];
      if (ch === "*") {
        regexStr += ".*";
      } else if (ch === "^") {
        regexStr += "(?:[^\\w\\-.%]|$)";
      } else if ("\\.+?()[]{}|$".indexOf(ch) !== -1) {
        regexStr += "\\" + ch;
      } else {
        regexStr += ch;
      }
    }

    if (anchorDomain) {
      regexStr = "^https?:\\/\\/(?:[^/?#]+\\.)*" + regexStr;
    } else if (anchorStart) {
      regexStr = "^" + regexStr;
    }
    if (anchorEnd) {
      regexStr += "$";
    }
    return new RegExp(regexStr, "i");
  }

  function matchesRulePattern(rule, lowerUrl) {
    if (rule.simpleSubstr !== null) {
      return lowerUrl.indexOf(rule.simpleSubstr) !== -1;
    }
    if (!rule.compiledRe) {
      try {
        rule.compiledRe = compileAbpPatternToRegex(rule.pattern, rule.isRegex);
      } catch (e) {
        rule.compiledRe = /$a/; // Unmatchable on invalid regex
      }
    }
    return rule.compiledRe.test(lowerUrl);
  }

  function matchesRuleOptions(rule, reqTypeBit, isMainFrame, isThirdParty, originHost) {
    if (rule.tp === 1 && !isThirdParty) return false;
    if (rule.tp === 0 && isThirdParty) return false;

    if (isMainFrame) {
      if (rule.exc) {
        if (rule.typeInc !== 0 && (rule.typeInc & TYPE_DOCUMENT) === 0) return false;
      } else {
        // On main_frame navigation, only evaluate explicit cross-origin $popup rules
        if ((rule.typeInc & TYPE_POPUP) === 0 || !isThirdParty || !originHost) return false;
      }
    } else {
      const effInc = rule.typeInc & NON_POPUP_MASK;
      if (effInc !== 0 && (effInc & reqTypeBit) === 0) return false;
      if (rule.typeInc !== 0 && effInc === 0 && (rule.typeInc & TYPE_POPUP) !== 0) {
        return false;
      }
      if (rule.typeExc !== 0 && (rule.typeExc & reqTypeBit) !== 0) return false;
    }

    if (rule.domInc && !hostMatchesPatternSet(originHost, rule.domInc)) return false;
    if (rule.domExc && hostMatchesPatternSet(originHost, rule.domExc)) return false;
    return true;
  }

  class AbpMatcher {
    constructor() {
      this.revision = "empty";
      this.h1Set = new Set();
      this.h3Set = new Set();
      this.hxSet = new Set();
      this.hoMap = new Map();
      this.hpMap = new Map();
      this.tkMap = new Map();
      this.fallbackRules = [];
      this.ruleCount = 0;
      this.decisionCache = new Map();
      this.hasTokenExceptions = false;
      this.hasTokenImportant = false;
      this.fallbackAc = null;
      this.plainFallbackCount = 0;
    }

    clear() {
      this.revision = "empty";
      this.h1Set.clear();
      this.h3Set.clear();
      this.hxSet.clear();
      this.hoMap.clear();
      this.hpMap.clear();
      this.tkMap.clear();
      this.fallbackRules = [];
      this.ruleCount = 0;
      this.decisionCache.clear();
      this.hasTokenExceptions = false;
      this.hasTokenImportant = false;
      this.fallbackAc = null;
      this.plainFallbackCount = 0;
    }

    compileFromTsv(tsvText, revision = "loaded") {
      this.clear();
      if (!tsvText) return;
      this.revision = revision || "loaded";
      let section = "";
      let start = 0;
      const len = tsvText.length;

      while (start < len) {
        let end = tsvText.indexOf("\n", start);
        if (end === -1) end = len;
        const line = tsvText.slice(start, end);
        start = end + 1;
        if (!line) continue;

        if (line.charCodeAt(0) === 64 /* '@' */) {
          section = line;
          continue;
        }

        if (section === "@H1") {
          this.h1Set.add(line);
          this.ruleCount++;
        } else if (section === "@H3") {
          this.h3Set.add(line);
          this.ruleCount++;
        } else if (section === "@HX") {
          this.hxSet.add(line);
          this.ruleCount++;
        } else if (section === "@HO") {
          const p = line.split("\t");
          if (p.length < 8) continue;
          const host = p[0];
          const rule = {
            exc: p[1] === "1",
            imp: p[2] === "1",
            tp: Number(p[3]),
            typeInc: Number(p[4]),
            typeExc: Number(p[5]),
            domInc: parseDomainField(p[6]),
            domExc: parseDomainField(p[7]),
            pattern: null,
            isRegex: false,
            simpleSubstr: null,
            compiledRe: null
          };
          let arr = this.hoMap.get(host);
          if (!arr) {
            arr = [];
            this.hoMap.set(host, arr);
          }
          arr.push(rule);
          this.ruleCount++;
        } else if (section === "@HP") {
          const p = line.split("\t");
          if (p.length < 9) continue;
          const host = p[0];
          const pat = p[1];
          const rule = {
            exc: p[2] === "1",
            imp: p[3] === "1",
            tp: Number(p[4]),
            typeInc: Number(p[5]),
            typeExc: Number(p[6]),
            domInc: parseDomainField(p[7]),
            domExc: parseDomainField(p[8]),
            pattern: pat,
            isRegex: false,
            simpleSubstr: null,
            compiledRe: null
          };
          let arr = this.hpMap.get(host);
          if (!arr) {
            arr = [];
            this.hpMap.set(host, arr);
          }
          arr.push(rule);
          this.ruleCount++;
        } else if (section === "@TK") {
          const p = line.split("\t");
          if (p.length < 10) continue;
          const token = p[0];
          const pat = p[1];
          const isRegex = p[2] === "1";
          const isPlainSubstr =
            !isRegex &&
            pat.indexOf("*") === -1 &&
            pat.indexOf("^") === -1 &&
            pat.indexOf("|") === -1;
          const rule = {
            exc: p[3] === "1",
            imp: p[4] === "1",
            tp: Number(p[5]),
            typeInc: Number(p[6]),
            typeExc: Number(p[7]),
            domInc: parseDomainField(p[8]),
            domExc: parseDomainField(p[9]),
            pattern: pat,
            isRegex,
            simpleSubstr: isPlainSubstr ? pat : null,
            compiledRe: null
          };
          if (rule.exc) this.hasTokenExceptions = true;
          if (rule.imp) this.hasTokenImportant = true;
          if (token) {
            let arr = this.tkMap.get(token);
            if (!arr) {
              arr = [];
              this.tkMap.set(token, arr);
            }
            arr.push(rule);
          } else {
            this.fallbackRules.push(rule);
          }
          this.ruleCount++;
        }
      }
      this.buildFallbackAutomaton();
    }

    buildFallbackAutomaton() {
      // Aho-Corasick over plain-substring fallback patterns only; regex
      // fallbacks keep their per-rule loop. Built only when there are
      // enough plain fallbacks for one scan to beat the loop.
      this.fallbackAc = null;
      this.plainFallbackCount = 0;
      const plains = [];
      for (let i = 0; i < this.fallbackRules.length; i++) {
        const r = this.fallbackRules[i];
        if (r.simpleSubstr !== null && r.simpleSubstr.length > 0) {
          plains.push(r);
          this.plainFallbackCount++;
        }
      }
      if (plains.length < 32) return;
      const root = { next: new Map(), fail: null, out: [] };
      for (const rule of plains) {
        let node = root;
        for (let i = 0; i < rule.simpleSubstr.length; i++) {
          const ch = rule.simpleSubstr[i];
          let child = node.next.get(ch);
          if (!child) {
            child = { next: new Map(), fail: null, out: [] };
            node.next.set(ch, child);
          }
          node = child;
        }
        node.out.push(rule);
      }
      const queue = [];
      for (const child of root.next.values()) {
        child.fail = root;
        queue.push(child);
      }
      for (let qi = 0; qi < queue.length; qi++) {
        const node = queue[qi];
        for (const [ch, child] of node.next.entries()) {
          let f = node.fail;
          while (f && !f.next.has(ch)) f = f.fail;
          child.fail = f ? f.next.get(ch) : root;
          if (child.fail.out.length > 0) child.out = child.out.concat(child.fail.out);
          queue.push(child);
        }
      }
      this.fallbackAc = root;
    }

    scanFallbackAutomaton(lowerUrl) {
      let matched = null;
      if (!this.fallbackAc) return null;
      let node = this.fallbackAc;
      let count = 0;
      for (let i = 0; i < lowerUrl.length; i++) {
        const ch = lowerUrl[i];
        while (node !== this.fallbackAc && !node.next.has(ch)) node = node.fail;
        node = node.next.get(ch) || this.fallbackAc;
        const out = node.out;
        if (out.length > 0) {
          if (matched === null) matched = new Set();
          for (let j = 0; j < out.length; j++) {
            const r = out[j];
            if (!matched.has(r)) {
              matched.add(r);
              count++;
            }
          }
          if (count >= this.plainFallbackCount) break;
        }
      }
      return matched === null ? EMPTY_MATCH_SET : matched;
    }

    match(rawUrl, reqHost, originHost, typeStr) {
      if (this.ruleCount === 0 || !reqHost) return { action: "none" };
      // Skip caching very long URLs (signed URLs, data: URIs) to prevent heap bloat.
      const cacheable =
        rawUrl.length <= MAX_CACHE_URL_LEN &&
        (rawUrl.startsWith("http://") || rawUrl.startsWith("https://"));
      if (!cacheable) {
        return this.matchUncached(rawUrl, reqHost, originHost, typeStr);
      }
      const key =
        typeStr + "\u0001" + (originHost || "") + "\u0001" + reqHost + "\u0001" + rawUrl;
      const cached = this.decisionCache.get(key);
      if (cached !== undefined) return cached;
      const result = this.matchUncached(rawUrl, reqHost, originHost, typeStr);
      if (this.decisionCache.size >= MAX_DECISION_CACHE) {
        // Evict oldest quarter in one batch to avoid single-entry thrash on busy pages.
        let drop = MAX_DECISION_CACHE >> 2;
        for (const k of this.decisionCache.keys()) {
          this.decisionCache.delete(k);
          if (--drop <= 0) break;
        }
      }
      this.decisionCache.set(key, result);
      return result;
    }

    matchUncached(rawUrl, reqHost, originHost, typeStr) {
      if (this.ruleCount === 0 || !reqHost) return { action: "none" };

      const reqTypeBit = mapResourceTypeBit(typeStr);
      const isMainFrame = typeStr === "main_frame";
      const isThirdParty =
        Boolean(originHost) && getBaseDomain(reqHost) !== getBaseDomain(originHost);

      let matchedBlock = false;
      let matchedImportantBlock = false;
      let matchedException = false;
      // Lazily computed once per match; only HP/TK rules need the lowercased URL.
      let lowerUrl = null;

      // 1. Walk host subdomains against H1 / H3 / HX / HO / HP
      let candidate = reqHost;
      while (candidate) {
        if (!isMainFrame) {
          if (this.hxSet.has(candidate)) {
            matchedException = true;
          }
          if (this.h1Set.has(candidate)) {
            matchedBlock = true;
          } else if (isThirdParty && this.h3Set.has(candidate)) {
            matchedBlock = true;
          }
        }

        const hoRules = this.hoMap.get(candidate);
        if (hoRules) {
          for (let i = 0; i < hoRules.length; i++) {
            const r = hoRules[i];
            if (!matchesRuleOptions(r, reqTypeBit, isMainFrame, isThirdParty, originHost)) continue;
            if (r.exc) {
              matchedException = true;
            } else {
              matchedBlock = true;
              if (r.imp) matchedImportantBlock = true;
            }
          }
        }

        const hpRules = this.hpMap.get(candidate);
        if (hpRules) {
          if (lowerUrl === null) lowerUrl = rawUrl.toLowerCase();
          for (let i = 0; i < hpRules.length; i++) {
            const r = hpRules[i];
            if (!matchesRuleOptions(r, reqTypeBit, isMainFrame, isThirdParty, originHost)) continue;
            if (matchesRulePattern(r, lowerUrl)) {
              if (r.exc) {
                matchedException = true;
              } else {
                matchedBlock = true;
                if (r.imp) matchedImportantBlock = true;
              }
            }
          }
        }

        const dot = candidate.indexOf(".");
        if (dot === -1) break;
        candidate = candidate.slice(dot + 1);
      }

      if (matchedImportantBlock) {
        return { action: "block", source: "easylist-important" };
      }

      // Skip the token/fallback scan when its outcome cannot change the
      // result: host rules already decided, and no token-stage rule
      // exists that could override (exception for blocks, $important
      // for exceptions). Flags were computed at load time.
      if (matchedBlock && !matchedException && !this.hasTokenExceptions) {
        return { action: "block", source: "easylist" };
      }
      if (matchedException && !this.hasTokenImportant) {
        return { action: "allow" };
      }

      // 2. Token-indexed general rules + regex fallbacks
      if (this.tkMap.size > 0 || this.fallbackRules.length > 0) {
        if (lowerUrl === null) lowerUrl = rawUrl.toLowerCase();
        TOKEN_RE.lastIndex = 0;
        let m;
        SHARED_CHECKED_TOKENS.clear();
        while ((m = TOKEN_RE.exec(lowerUrl)) !== null) {
          const tok = m[0];
          if (SHARED_CHECKED_TOKENS.has(tok)) continue;
          SHARED_CHECKED_TOKENS.add(tok);
          const bucket = this.tkMap.get(tok);
          if (!bucket) continue;
          for (let i = 0; i < bucket.length; i++) {
            const r = bucket[i];
            if (!matchesRuleOptions(r, reqTypeBit, isMainFrame, isThirdParty, originHost)) continue;
            if (matchesRulePattern(r, lowerUrl)) {
              if (r.exc) {
                matchedException = true;
              } else {
                matchedBlock = true;
                if (r.imp) return { action: "block", source: "easylist-important" };
              }
            }
          }
        }

        const acMatched = this.fallbackAc ? this.scanFallbackAutomaton(lowerUrl) : null;
        for (let i = 0; i < this.fallbackRules.length; i++) {
          const r = this.fallbackRules[i];
          if (!matchesRuleOptions(r, reqTypeBit, isMainFrame, isThirdParty, originHost)) continue;
          const patternMatched =
            acMatched && r.simpleSubstr !== null && r.simpleSubstr.length > 0
              ? acMatched.has(r)
              : matchesRulePattern(r, lowerUrl);
          if (patternMatched) {
            if (r.exc) {
              matchedException = true;
            } else {
              matchedBlock = true;
              if (r.imp) return { action: "block", source: "easylist-important" };
            }
          }
        }
      }

      if (matchedException) return { action: "allow" };
      if (matchedBlock) return { action: "block", source: "easylist" };
      return { action: "none" };
    }
  }

  function filterValidSelectors(rawSelectorsText) {
    if (!rawSelectorsText) return [];
    const supportsSelector =
      typeof CSS !== "undefined" && typeof CSS.supports === "function";
    const lines = rawSelectorsText.split("\n");
    const valid = [];
    for (let i = 0; i < lines.length; i++) {
      const sel = lines[i].trim();
      if (!sel) continue;
      if (supportsSelector) {
        try {
          if (!CSS.supports("selector(" + sel + ")")) continue;
        } catch (e) {
          continue;
        }
      }
      valid.push(sel);
    }
    return valid;
  }

  function formatSelectorBatches(selectors, excludedSet = null, chunkSize = 200) {
    if (!selectors || selectors.length === 0) return "";
    const chunks = [];
    let batch = [];
    const flush = () => {
      if (batch.length === 0) return;
      chunks.push(
        batch.join(",\n") +
          " {\n  display: none !important;\n  visibility: hidden !important;\n  height: 0 !important;\n  min-height: 0 !important;\n  pointer-events: none !important;\n}\n"
      );
      batch = [];
    };
    for (let i = 0; i < selectors.length; i++) {
      const sel = selectors[i];
      if (excludedSet && excludedSet.has(sel)) continue;
      batch.push(sel);
      if (batch.length >= chunkSize) flush();
    }
    flush();
    return chunks.join("\n");
  }

  function buildValidatedGenericCss(rawSelectorsText, chunkSize = 200) {
    return formatSelectorBatches(filterValidSelectors(rawSelectorsText), null, chunkSize);
  }

  root.DextopAbpEngine = {
    AbpMatcher,
    filterValidSelectors,
    formatSelectorBatches,
    buildValidatedGenericCss
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
