import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";

const zapperPath = path.resolve(
  "app/src/main/assets/extensions/dextop_adblock/zapper.js"
);
const code = fs.readFileSync(zapperPath, "utf8");

function loadZapper({ incognito = false } = {}) {
  const sentMessages = [];
  const docListeners = new Map();
  const winListeners = new Map();
  const elements = new Map();

  function makeEl(tag, attrs = {}) {
    const styleProps = new Map();
    return {
      nodeType: 1,
      tagName: tag.toUpperCase(),
      id: attrs.id || "",
      classList: attrs.classes || [],
      parentElement: attrs.parent || null,
      children: attrs.children || [],
      textContent: "",
      disabled: false,
      style: {
        cssText: "",
        display: "",
        setProperty(k, v, p) {
          styleProps.set(k, { v, p: p || "" });
        },
        getPropertyValue(k) {
          return styleProps.get(k)?.v || "";
        },
        getPropertyPriority(k) {
          return styleProps.get(k)?.p || "";
        },
        removeProperty(k) {
          styleProps.delete(k);
        }
      },
      getBoundingClientRect() {
        return { top: 10, left: 20, width: 120, height: 40 };
      },
      appendChild(child) {
        if (child.id) elements.set(child.id, child);
        this.children.push(child);
        child.parentElement = this;
      },
      remove() {
        if (this.id) elements.delete(this.id);
      },
      addEventListener() {}
    };
  }

  const root = makeEl("html");
  const document = {
    documentElement: root,
    createElement: (t) => makeEl(t),
    addEventListener(type, fn) {
      docListeners.set(type, fn);
    },
    removeEventListener(type) {
      docListeners.delete(type);
    }
  };
  const window = {
    location: { hostname: "example.com" },
    addEventListener(type, fn) {
      winListeners.set(type, fn);
    },
    removeEventListener(type) {
      winListeners.delete(type);
    }
  };
  const browser = {
    extension: { inIncognitoContext: incognito },
    runtime: {
      onMessage: { addListener() {} },
      sendMessage(msg) {
        sentMessages.push(msg);
        return Promise.resolve({ ok: true });
      }
    }
  };

  vm.runInNewContext(code, { window, document, browser, CSS: { escape: (s) => s } });
  return { helpers: window.__dextopZapperHelpers, sentMessages, elements, makeEl, docListeners };
}

test("zapper rejects overly broad or CSS-injection selectors", () => {
  const { helpers } = loadZapper();
  assert.equal(helpers.sanitizeSelector("*"), null);
  assert.equal(helpers.sanitizeSelector("html"), null);
  assert.equal(helpers.sanitizeSelector("body"), null);
  assert.equal(helpers.sanitizeSelector(":root"), null);
  assert.equal(helpers.sanitizeSelector(".ad{color:red}"), null);
  assert.equal(helpers.sanitizeSelector(".promo;display:block"), null);
  assert.equal(helpers.sanitizeSelector(".cookie-banner"), ".cookie-banner");
});

test("zapper prefers clean semantic id over class chain and skips hash classes", () => {
  const { helpers, makeEl } = loadZapper();
  const withId = makeEl("div", { id: "promo-banner", classes: ["css-1a2b3c4d"] });
  assert.equal(helpers.buildSelector(withId), "#promo-banner");

  const withHashAndSemantic = makeEl("aside", {
    classes: ["css-9x8y7z6", "sticky-cta", "dextop-ignore"]
  });
  assert.equal(helpers.buildSelector(withHashAndSemantic), "aside.sticky-cta");
});

test("zapper lifecycle attaches and removes overlay cleanly", () => {
  const { helpers, elements, docListeners } = loadZapper();
  assert.equal(helpers.isActive(), false);
  assert.equal(docListeners.size, 0);

  helpers.start();
  assert.equal(helpers.isActive(), true);
  assert.ok(elements.has("dextop-zapper-outline"));
  assert.ok(elements.has("dextop-zapper-bar"));
  assert.ok(docListeners.has("click"));

  helpers.stop();
  assert.equal(helpers.isActive(), false);
  assert.equal(elements.size, 0);
  assert.equal(docListeners.size, 0);
});
