import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import crypto from "node:crypto";
import { decodePngDataUrl } from "./qr_test_helper.mjs";

const VOID_TAGS = new Set([
  "area", "base", "br", "col", "embed", "hr", "img", "input",
  "link", "meta", "param", "source", "track", "wbr",
]);

const RAW_TEXT_TAGS = new Set(["script", "style", "textarea", "title"]);

export function decodeHtmlEntities(str) {
  return String(str)
    .replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(Number(n)))
    .replace(/&#x([0-9a-f]+);/gi, (_, h) => String.fromCodePoint(parseInt(h, 16)))
    .replace(/&nbsp;/g, "\u00a0")
    .replace(/&quot;/g, "\"")
    .replace(/&apos;|&#39;/g, "'")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&amp;/g, "&");
}

function escapeHtml(str) {
  return String(str)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function camelToKebab(prop) {
  return String(prop).replace(/[A-Z]/g, (m) => `-${m.toLowerCase()}`);
}

function kebabToCamel(attr) {
  return String(attr).replace(/-([a-z])/g, (_, ch) => ch.toUpperCase());
}

function parseAttributes(rawAttrs) {
  const attrs = new Map();
  const re = /([a-zA-Z_:][a-zA-Z0-9_.:-]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?/g;
  let m;
  while ((m = re.exec(rawAttrs)) !== null) {
    const name = m[1].toLowerCase();
    const rawVal = m[2] ?? m[3] ?? m[4] ?? "";
    attrs.set(name, decodeHtmlEntities(rawVal));
  }
  return attrs;
}

export class MockEvent {
  constructor(type, init = {}) {
    this.type = String(type);
    this.bubbles = init.bubbles !== undefined ? Boolean(init.bubbles) : true;
    this.cancelable = init.cancelable !== undefined ? Boolean(init.cancelable) : true;
    this.defaultPrevented = false;
    this.propagationStopped = false;
    this.immediatePropagationStopped = false;
    this.target = null;
    this.currentTarget = null;
    this.detail = init.detail;
    this.key = init.key;
    this.code = init.code;
    this.clientX = init.clientX ?? 0;
    this.clientY = init.clientY ?? 0;
  }
  preventDefault() {
    if (this.cancelable) this.defaultPrevented = true;
  }
  stopPropagation() {
    this.propagationStopped = true;
  }
  stopImmediatePropagation() {
    this.propagationStopped = true;
    this.immediatePropagationStopped = true;
  }
}

export class MockTextNode {
  constructor(data, ownerDocument = null) {
    this.nodeType = 3;
    this.nodeName = "#text";
    this.data = String(data ?? "");
    this.parentNode = null;
    this.ownerDocument = ownerDocument;
  }
  get textContent() {
    return this.data;
  }
  set textContent(v) {
    this.data = String(v ?? "");
  }
  remove() {
    if (this.parentNode) this.parentNode.removeChild(this);
  }
}

function splitSelectorList(selector) {
  const parts = [];
  let cur = "";
  let bracket = 0;
  let paren = 0;
  let quote = null;
  for (let i = 0; i < selector.length; i++) {
    const ch = selector[i];
    if (quote) {
      cur += ch;
      if (ch === quote && selector[i - 1] !== "\\") quote = null;
      continue;
    }
    if (ch === '"' || ch === "'") {
      quote = ch;
      cur += ch;
    } else if (ch === "[") {
      bracket++;
      cur += ch;
    } else if (ch === "]") {
      bracket = Math.max(0, bracket - 1);
      cur += ch;
    } else if (ch === "(") {
      paren++;
      cur += ch;
    } else if (ch === ")") {
      paren = Math.max(0, paren - 1);
      cur += ch;
    } else if (ch === "," && bracket === 0 && paren === 0) {
      if (cur.trim()) parts.push(cur.trim());
      cur = "";
    } else {
      cur += ch;
    }
  }
  if (cur.trim()) parts.push(cur.trim());
  return parts;
}

function tokenizeComplexSelector(sel) {
  // Returns array alternating compound selector strings and combinators (' ', '>', '+')
  const tokens = [];
  let cur = "";
  let bracket = 0;
  let paren = 0;
  let quote = null;
  let i = 0;
  while (i < sel.length) {
    const ch = sel[i];
    if (quote) {
      cur += ch;
      if (ch === quote && sel[i - 1] !== "\\") quote = null;
      i++;
      continue;
    }
    if (ch === '"' || ch === "'") {
      quote = ch;
      cur += ch;
      i++;
    } else if (ch === "[") {
      bracket++;
      cur += ch;
      i++;
    } else if (ch === "]") {
      bracket = Math.max(0, bracket - 1);
      cur += ch;
      i++;
    } else if (ch === "(") {
      paren++;
      cur += ch;
      i++;
    } else if (ch === ")") {
      paren = Math.max(0, paren - 1);
      cur += ch;
      i++;
    } else if (bracket === 0 && paren === 0 && (ch === ">" || ch === "+" || /\s/.test(ch))) {
      if (cur) {
        tokens.push(cur);
        cur = "";
      }
      while (i < sel.length && /\s/.test(sel[i])) i++;
      if (i < sel.length && (sel[i] === ">" || sel[i] === "+")) {
        tokens.push(sel[i]);
        i++;
        while (i < sel.length && /\s/.test(sel[i])) i++;
      } else if (tokens.length > 0 && tokens[tokens.length - 1] !== ">" && tokens[tokens.length - 1] !== "+") {
        tokens.push(" ");
      }
    } else {
      cur += ch;
      i++;
    }
  }
  if (cur) tokens.push(cur);
  if (tokens.length > 0 && (tokens[tokens.length - 1] === " " || tokens[tokens.length - 1] === ">" || tokens[tokens.length - 1] === "+")) {
    tokens.pop();
  }
  return tokens;
}

function matchesCompound(el, compound) {
  if (!el || el.nodeType !== 1) return false;
  let i = 0;
  while (i < compound.length) {
    const ch = compound[i];
    if (ch === "*") {
      i++;
    } else if (ch === "#") {
      i++;
      let id = "";
      while (i < compound.length && /[a-zA-Z0-9_-]/.test(compound[i])) id += compound[i++];
      if (el.id !== id) return false;
    } else if (ch === ".") {
      i++;
      let cls = "";
      while (i < compound.length && /[a-zA-Z0-9_-]/.test(compound[i])) cls += compound[i++];
      if (!el.classList.contains(cls)) return false;
    } else if (ch === "[") {
      const end = compound.indexOf("]", i);
      if (end === -1) return false;
      const expr = compound.slice(i + 1, end).trim();
      i = end + 1;
      const m = /^([a-zA-Z0-9_.:-]+)(?:\s*([*^$|~]?=)\s*(?:"([^"]*)"|'([^']*)'|([^\s\]]+)))?$/.exec(expr);
      if (!m) return false;
      const attrName = m[1].toLowerCase();
      const op = m[2];
      const expected = m[3] ?? m[4] ?? m[5] ?? "";
      if (!el.hasAttribute(attrName)) return false;
      if (op) {
        const actual = String(el.getAttribute(attrName) ?? "");
        if (op === "=" && actual !== expected) return false;
        if (op === "*=" && !actual.includes(expected)) return false;
        if (op === "^=" && !actual.startsWith(expected)) return false;
        if (op === "$=" && !actual.endsWith(expected)) return false;
        if (op === "~=" && !actual.split(/\s+/).includes(expected)) return false;
        if (op === "|=" && actual !== expected && !actual.startsWith(`${expected}-`)) return false;
      }
    } else if (ch === ":") {
      i++;
      let pseudo = "";
      while (i < compound.length && /[a-zA-Z0-9_-]/.test(compound[i])) pseudo += compound[i++];
      if (compound[i] === "(") {
        let depth = 1;
        let inner = "";
        i++;
        while (i < compound.length && depth > 0) {
          if (compound[i] === "(") depth++;
          else if (compound[i] === ")") {
            depth--;
            if (depth === 0) { i++; break; }
          }
          inner += compound[i++];
        }
        if (pseudo === "not" && matchesSelector(el, inner)) return false;
      } else {
        if (pseudo === "checked" && !el.checked) return false;
        if (pseudo === "disabled" && !el.disabled) return false;
      }
    } else if (/[a-zA-Z0-9_-]/.test(ch)) {
      let tag = "";
      while (i < compound.length && /[a-zA-Z0-9_-]/.test(compound[i])) tag += compound[i++];
      if (el.tagName.toLowerCase() !== tag.toLowerCase()) return false;
    } else {
      i++;
    }
  }
  return true;
}

function matchesSelector(el, selector) {
  const list = splitSelectorList(String(selector || ""));
  for (const single of list) {
    const tokens = tokenizeComplexSelector(single);
    if (tokens.length === 0) continue;
    if (!matchesCompound(el, tokens[tokens.length - 1])) continue;
    let ok = true;
    let cur = el;
    for (let idx = tokens.length - 2; idx >= 1; idx -= 2) {
      const comb = tokens[idx];
      const targetComp = tokens[idx - 1];
      if (comb === ">") {
        cur = cur.parentElement;
        if (!cur || !matchesCompound(cur, targetComp)) { ok = false; break; }
      } else if (comb === "+") {
        cur = cur.previousElementSibling;
        if (!cur || !matchesCompound(cur, targetComp)) { ok = false; break; }
      } else {
        let anc = cur.parentElement;
        let found = null;
        while (anc) {
          if (matchesCompound(anc, targetComp)) { found = anc; break; }
          anc = anc.parentElement;
        }
        if (!found) { ok = false; break; }
        cur = found;
      }
    }
    if (ok) return true;
  }
  return false;
}

class MockCanvasContext2D {
  constructor(canvas) {
    this.canvas = canvas;
    this._buf = new Uint8ClampedArray(Math.max(1, canvas.width * canvas.height) * 4);
    this.fillStyle = "#000000";
  }
  _ensureSize() {
    const need = Math.max(1, this.canvas.width * this.canvas.height) * 4;
    if (this._buf.length !== need) {
      this._buf = new Uint8ClampedArray(need);
    }
  }
  clearRect(x, y, w, h) {
    this._ensureSize();
    const cw = this.canvas.width;
    const ch = this.canvas.height;
    const x0 = Math.max(0, Math.floor(x));
    const y0 = Math.max(0, Math.floor(y));
    const x1 = Math.min(cw, Math.ceil(x + w));
    const y1 = Math.min(ch, Math.ceil(y + h));
    for (let yy = y0; yy < y1; yy++) {
      for (let xx = x0; xx < x1; xx++) {
        const i = (yy * cw + xx) * 4;
        this._buf[i] = this._buf[i + 1] = this._buf[i + 2] = this._buf[i + 3] = 0;
      }
    }
  }
  fillRect(x, y, w, h) {
    this._ensureSize();
    const cw = this.canvas.width;
    const ch = this.canvas.height;
    const x0 = Math.max(0, Math.floor(x));
    const y0 = Math.max(0, Math.floor(y));
    const x1 = Math.min(cw, Math.ceil(x + w));
    const y1 = Math.min(ch, Math.ceil(y + h));
    const isWhite = /fff|white/i.test(String(this.fillStyle));
    const val = isWhite ? 255 : 0;
    for (let yy = y0; yy < y1; yy++) {
      for (let xx = x0; xx < x1; xx++) {
        const i = (yy * cw + xx) * 4;
        this._buf[i] = this._buf[i + 1] = this._buf[i + 2] = val;
        this._buf[i + 3] = 255;
      }
    }
  }
  drawImage(src, ...args) {
    this._ensureSize();
    const srcW = src?.width || 0;
    const srcH = src?.height || 0;
    const srcData = src?._rgba || src?._ctx2d?._buf;
    if (!srcW || !srcH || !srcData) return;

    let sx = 0, sy = 0, sw = srcW, sh = srcH;
    let dx = 0, dy = 0, dw = this.canvas.width, dh = this.canvas.height;
    if (args.length === 2) {
      [dx, dy] = args;
      dw = srcW;
      dh = srcH;
    } else if (args.length === 4) {
      [dx, dy, dw, dh] = args;
    } else if (args.length === 8) {
      [sx, sy, sw, sh, dx, dy, dw, dh] = args;
    }
    const cw = this.canvas.width;
    const ch = this.canvas.height;
    for (let y = 0; y < dh; y++) {
      const ty = Math.floor(dy + y);
      if (ty < 0 || ty >= ch) continue;
      const fy = Math.min(srcH - 1, Math.max(0, Math.floor(sy + (y * sh) / Math.max(1, dh))));
      for (let x = 0; x < dw; x++) {
        const tx = Math.floor(dx + x);
        if (tx < 0 || tx >= cw) continue;
        const fx = Math.min(srcW - 1, Math.max(0, Math.floor(sx + (x * sw) / Math.max(1, dw))));
        const sIdx = (fy * srcW + fx) * 4;
        const dIdx = (ty * cw + tx) * 4;
        this._buf[dIdx] = srcData[sIdx];
        this._buf[dIdx + 1] = srcData[sIdx + 1];
        this._buf[dIdx + 2] = srcData[sIdx + 2];
        this._buf[dIdx + 3] = srcData[sIdx + 3];
      }
    }
  }
  createImageData(w, h) {
    return { width: w, height: h, data: new Uint8ClampedArray(w * h * 4) };
  }
  putImageData(imgData, dx = 0, dy = 0) {
    this._ensureSize();
    const cw = this.canvas.width;
    const ch = this.canvas.height;
    for (let y = 0; y < imgData.height; y++) {
      const ty = dy + y;
      if (ty < 0 || ty >= ch) continue;
      for (let x = 0; x < imgData.width; x++) {
        const tx = dx + x;
        if (tx < 0 || tx >= cw) continue;
        const s = (y * imgData.width + x) * 4;
        const d = (ty * cw + tx) * 4;
        this._buf[d] = imgData.data[s];
        this._buf[d + 1] = imgData.data[s + 1];
        this._buf[d + 2] = imgData.data[s + 2];
        this._buf[d + 3] = imgData.data[s + 3];
      }
    }
  }
  getImageData(sx = 0, sy = 0, sw = this.canvas.width, sh = this.canvas.height) {
    this._ensureSize();
    const cw = this.canvas.width;
    const ch = this.canvas.height;
    const data = new Uint8ClampedArray(sw * sh * 4);
    for (let y = 0; y < sh; y++) {
      const yy = sy + y;
      if (yy < 0 || yy >= ch) continue;
      for (let x = 0; x < sw; x++) {
        const xx = sx + x;
        if (xx < 0 || xx >= cw) continue;
        const s = (yy * cw + xx) * 4;
        const d = (y * sw + x) * 4;
        data[d] = this._buf[s];
        data[d + 1] = this._buf[s + 1];
        data[d + 2] = this._buf[s + 2];
        data[d + 3] = this._buf[s + 3];
      }
    }
    return { width: sw, height: sh, data };
  }
}

export class MockElement {
  constructor(tagName, ownerDocument = null) {
    this.nodeType = 1;
    this.tagName = String(tagName).toUpperCase();
    this.nodeName = this.tagName;
    this.ownerDocument = ownerDocument;
    this.attributes = new Map();
    this.childNodes = [];
    this.parentNode = null;
    this._listeners = new Map();
    this._value = undefined;
    this._checked = false;
    this._disabled = false;
    this._width = 300;
    this._height = 150;
    this._ctx2d = null;
    this.files = [];
    this.srcObject = null;
    this.videoWidth = 0;
    this.videoHeight = 0;
    this.readyState = 0;
    this._styleMap = new Map();

    const self = this;
    this.classList = {
      _set() {
        const raw = self.attributes.get("class") || "";
        return raw.trim() ? raw.trim().split(/\s+/) : [];
      },
      _save(arr) {
        self.attributes.set("class", arr.join(" "));
      },
      add(...tokens) {
        const arr = this._set();
        for (const t of tokens) {
          if (t && !arr.includes(t)) arr.push(t);
        }
        this._save(arr);
      },
      remove(...tokens) {
        const arr = this._set().filter((c) => !tokens.includes(c));
        this._save(arr);
      },
      toggle(token, force) {
        const has = this.contains(token);
        const want = force !== undefined ? Boolean(force) : !has;
        if (want && !has) this.add(token);
        if (!want && has) this.remove(token);
        return want;
      },
      contains(token) {
        return this._set().includes(token);
      },
      replace(oldCls, newCls) {
        if (!this.contains(oldCls)) return false;
        this.remove(oldCls);
        this.add(newCls);
        return true;
      },
    };

    this.dataset = new Proxy(
      {},
      {
        get(_, prop) {
          if (typeof prop !== "string") return undefined;
          const attr = `data-${camelToKebab(prop)}`;
          return self.attributes.has(attr) ? self.attributes.get(attr) : undefined;
        },
        set(_, prop, val) {
          if (typeof prop !== "string") return true;
          const attr = `data-${camelToKebab(prop)}`;
          self.attributes.set(attr, String(val));
          return true;
        },
        deleteProperty(_, prop) {
          if (typeof prop !== "string") return true;
          self.attributes.delete(`data-${camelToKebab(prop)}`);
          return true;
        },
        ownKeys() {
          const keys = [];
          for (const k of self.attributes.keys()) {
            if (k.startsWith("data-")) keys.push(kebabToCamel(k.slice(5)));
          }
          return keys;
        },
        getOwnPropertyDescriptor(_, prop) {
          const attr = `data-${camelToKebab(prop)}`;
          if (!self.attributes.has(attr)) return undefined;
          return { enumerable: true, configurable: true, value: self.attributes.get(attr) };
        },
      }
    );

    this.style = new Proxy(
      {
        setProperty(name, value) {
          self._styleMap.set(String(name), String(value));
        },
        getPropertyValue(name) {
          return self._styleMap.get(String(name)) || "";
        },
        removeProperty(name) {
          self._styleMap.delete(String(name));
        },
      },
      {
        get(target, prop) {
          if (prop in target) return target[prop];
          if (prop === "cssText") {
            return Array.from(self._styleMap.entries()).map(([k, v]) => `${k}:${v}`).join(";");
          }
          return self._styleMap.get(camelToKebab(prop)) || "";
        },
        set(_, prop, val) {
          if (prop === "cssText") {
            self._styleMap.clear();
            for (const part of String(val || "").split(";")) {
              const idx = part.indexOf(":");
              if (idx > 0) {
                self._styleMap.set(part.slice(0, idx).trim(), part.slice(idx + 1).trim());
              }
            }
            return true;
          }
          self._styleMap.set(camelToKebab(prop), String(val ?? ""));
          return true;
        },
      }
    );
  }

  get id() {
    return this.attributes.get("id") || "";
  }
  set id(v) {
    this.attributes.set("id", String(v));
  }

  get className() {
    return this.attributes.get("class") || "";
  }
  set className(v) {
    this.attributes.set("class", String(v));
  }

  get parentElement() {
    return this.parentNode && this.parentNode.nodeType === 1 ? this.parentNode : null;
  }

  get children() {
    return this.childNodes.filter((c) => c.nodeType === 1);
  }
  get firstChild() {
    return this.childNodes[0] || null;
  }
  get firstElementChild() {
    return this.children[0] || null;
  }
  get lastElementChild() {
    const ch = this.children;
    return ch[ch.length - 1] || null;
  }
  get nextElementSibling() {
    if (!this.parentNode) return null;
    const ch = this.parentNode.children;
    const idx = ch.indexOf(this);
    return idx >= 0 && idx + 1 < ch.length ? ch[idx + 1] : null;
  }
  get previousElementSibling() {
    if (!this.parentNode) return null;
    const ch = this.parentNode.children;
    const idx = ch.indexOf(this);
    return idx > 0 ? ch[idx - 1] : null;
  }

  get width() {
    return this.attributes.has("width") ? Number(this.attributes.get("width")) : this._width;
  }
  set width(v) {
    this._width = Number(v);
    this.attributes.set("width", String(v));
  }
  get height() {
    return this.attributes.has("height") ? Number(this.attributes.get("height")) : this._height;
  }
  set height(v) {
    this._height = Number(v);
    this.attributes.set("height", String(v));
  }

  get value() {
    if (this._value !== undefined) return this._value;
    if (this.tagName === "SELECT") {
      const opts = this.querySelectorAll("option");
      const sel = opts.find((o) => o.hasAttribute("selected")) || opts[0];
      return sel ? sel.value : "";
    }
    if (this.tagName === "TEXTAREA") return this.textContent;
    return this.attributes.get("value") || "";
  }
  set value(v) {
    this._value = String(v ?? "");
    if (this.tagName === "TEXTAREA") {
      this.textContent = this._value;
    } else if (this.tagName === "SELECT") {
      for (const opt of this.querySelectorAll("option")) {
        if (opt.value === this._value) opt.setAttribute("selected", "");
        else opt.removeAttribute("selected");
      }
    } else {
      this.attributes.set("value", this._value);
    }
  }

  get checked() {
    return this._checked || this.hasAttribute("checked");
  }
  set checked(v) {
    this._checked = Boolean(v);
    if (this._checked) this.attributes.set("checked", "");
    else this.attributes.delete("checked");
  }

  get disabled() {
    return this._disabled || this.hasAttribute("disabled");
  }
  set disabled(v) {
    this._disabled = Boolean(v);
    if (this._disabled) this.attributes.set("disabled", "");
    else this.attributes.delete("disabled");
  }

  setAttribute(name, val) {
    const k = String(name).toLowerCase();
    const v = String(val ?? "");
    this.attributes.set(k, v);
    if (k === "style") this.style.cssText = v;
    if (k === "checked") this._checked = true;
    if (k === "disabled") this._disabled = true;
  }
  getAttribute(name) {
    const k = String(name).toLowerCase();
    return this.attributes.has(k) ? this.attributes.get(k) : null;
  }
  hasAttribute(name) {
    return this.attributes.has(String(name).toLowerCase());
  }
  removeAttribute(name) {
    const k = String(name).toLowerCase();
    this.attributes.delete(k);
    if (k === "checked") this._checked = false;
    if (k === "disabled") this._disabled = false;
  }
  getAttributeNames() {
    return Array.from(this.attributes.keys());
  }

  appendChild(node) {
    if (!node) return node;
    if (node.parentNode) node.parentNode.removeChild(node);
    node.parentNode = this;
    node.ownerDocument = this.ownerDocument;
    this.childNodes.push(node);
    return node;
  }
  removeChild(node) {
    const idx = this.childNodes.indexOf(node);
    if (idx >= 0) {
      this.childNodes.splice(idx, 1);
      node.parentNode = null;
    }
    return node;
  }
  insertBefore(newNode, refNode) {
    if (!refNode) return this.appendChild(newNode);
    const idx = this.childNodes.indexOf(refNode);
    if (idx < 0) return this.appendChild(newNode);
    if (newNode.parentNode) newNode.parentNode.removeChild(newNode);
    newNode.parentNode = this;
    newNode.ownerDocument = this.ownerDocument;
    this.childNodes.splice(idx, 0, newNode);
    return newNode;
  }
  replaceChildren(...nodes) {
    while (this.childNodes.length) {
      this.childNodes[0].parentNode = null;
      this.childNodes.shift();
    }
    for (const n of nodes) {
      this.appendChild(typeof n === "string" ? new MockTextNode(n, this.ownerDocument) : n);
    }
  }
  remove() {
    if (this.parentNode) this.parentNode.removeChild(this);
  }
  append(...nodes) {
    for (const n of nodes) {
      this.appendChild(typeof n === "string" ? new MockTextNode(n, this.ownerDocument) : n);
    }
  }

  get textContent() {
    if (this.childNodes.length === 0) return "";
    return this.childNodes.map((c) => c.textContent).join("");
  }
  set textContent(v) {
    this.childNodes = [];
    if (v !== null && v !== undefined && String(v) !== "") {
      this.appendChild(new MockTextNode(String(v), this.ownerDocument));
    }
  }

  get innerHTML() {
    return this.childNodes
      .map((c) => (c.nodeType === 3 ? escapeHtml(c.data) : c.outerHTML))
      .join("");
  }
  set innerHTML(html) {
    this.childNodes = [];
    const nodes = parseHtmlFragment(String(html ?? ""), this.ownerDocument);
    for (const n of nodes) this.appendChild(n);
  }

  get outerHTML() {
    const tag = this.tagName.toLowerCase();
    const attrParts = [];
    for (const [k, v] of this.attributes.entries()) {
      attrParts.push(v === "" && (k === "disabled" || k === "checked" || k === "selected") ? k : `${k}="${escapeHtml(v)}"`);
    }
    const open = attrParts.length ? `<${tag} ${attrParts.join(" ")}>` : `<${tag}>`;
    if (VOID_TAGS.has(tag)) return open;
    return `${open}${this.innerHTML}</${tag}>`;
  }

  matches(selector) {
    return matchesSelector(this, selector);
  }
  closest(selector) {
    let cur = this;
    while (cur && cur.nodeType === 1) {
      if (matchesSelector(cur, selector)) return cur;
      cur = cur.parentElement;
    }
    return null;
  }
  querySelectorAll(selector) {
    const out = [];
    const walk = (node) => {
      for (const ch of node.children) {
        if (matchesSelector(ch, selector)) out.push(ch);
        walk(ch);
      }
    };
    walk(this);
    return out;
  }
  querySelector(selector) {
    const walk = (node) => {
      for (const ch of node.children) {
        if (matchesSelector(ch, selector)) return ch;
        const found = walk(ch);
        if (found) return found;
      }
      return null;
    };
    return walk(this);
  }

  addEventListener(type, listener, opts = {}) {
    if (typeof listener !== "function") return;
    if (!this._listeners.has(type)) this._listeners.set(type, []);
    this._listeners.get(type).push({ listener, once: Boolean(opts && opts.once) });
  }
  removeEventListener(type, listener) {
    const list = this._listeners.get(type);
    if (!list) return;
    this._listeners.set(type, list.filter((e) => e.listener !== listener));
  }
  dispatchEvent(event) {
    if (!event.target) event.target = this;
    const chain = [];
    let cur = this;
    while (cur) {
      chain.push(cur);
      cur = cur.parentNode;
    }
    if (this.ownerDocument) {
      if (!chain.includes(this.ownerDocument)) chain.push(this.ownerDocument);
      if (this.ownerDocument.defaultView) chain.push(this.ownerDocument.defaultView);
    }

    for (let i = 0; i < chain.length; i++) {
      const target = chain[i];
      if (!target || typeof target._invokeListeners !== "function") continue;
      event.currentTarget = target;
      target._invokeListeners(event);
      if (!event.bubbles || event.propagationStopped) break;
    }
    return !event.defaultPrevented;
  }
  _invokeListeners(event) {
    const list = this._listeners.get(event.type);
    if (!list || list.length === 0) return;
    const snapshot = list.slice();
    for (const entry of snapshot) {
      if (entry.once) this.removeEventListener(event.type, entry.listener);
      entry.listener.call(this, event);
      if (event.immediatePropagationStopped) break;
    }
  }
  click() {
    const ev = new MockEvent("click", { bubbles: true, cancelable: true });
    this.dispatchEvent(ev);
    if (this.tagName === "INPUT" && this.getAttribute("type") === "checkbox" && !ev.defaultPrevented) {
      this.checked = !this.checked;
      this.dispatchEvent(new MockEvent("change", { bubbles: true }));
    }
  }
  focus() {}
  blur() {}
  scrollIntoView() {}
  play() { return Promise.resolve(); }
  pause() {}
  getContext(type) {
    if (this.tagName !== "CANVAS" || type !== "2d") return null;
    if (!this._ctx2d) this._ctx2d = new MockCanvasContext2D(this);
    return this._ctx2d;
  }
}

export function parseHtmlFragment(html, ownerDocument = null) {
  const root = new MockElement("__fragment__", ownerDocument);
  const stack = [root];
  const src = String(html || "");
  let i = 0;

  while (i < src.length) {
    const lt = src.indexOf("<", i);
    if (lt === -1) {
      const text = src.slice(i);
      if (text) stack[stack.length - 1].appendChild(new MockTextNode(decodeHtmlEntities(text), ownerDocument));
      break;
    }
    if (lt > i) {
      const text = src.slice(i, lt);
      stack[stack.length - 1].appendChild(new MockTextNode(decodeHtmlEntities(text), ownerDocument));
    }

    if (src.startsWith("<!--", lt)) {
      const end = src.indexOf("-->", lt + 4);
      i = end === -1 ? src.length : end + 3;
      continue;
    }
    if (src.startsWith("<!", lt) || src.startsWith("<?", lt)) {
      const end = src.indexOf(">", lt + 2);
      i = end === -1 ? src.length : end + 1;
      continue;
    }

    // Parse tag header respecting quotes
    let j = lt + 1;
    let quote = null;
    while (j < src.length) {
      const ch = src[j];
      if (quote) {
        if (ch === quote) quote = null;
      } else if (ch === '"' || ch === "'") {
        quote = ch;
      } else if (ch === ">") {
        break;
      }
      j++;
    }
    if (j >= src.length) {
      stack[stack.length - 1].appendChild(new MockTextNode(src.slice(lt), ownerDocument));
      break;
    }

    const inner = src.slice(lt + 1, j).trim();
    i = j + 1;

    if (!inner) continue;
    if (inner[0] === "/") {
      const closeTag = inner.slice(1).trim().toLowerCase();
      for (let k = stack.length - 1; k >= 1; k--) {
        if (stack[k].tagName.toLowerCase() === closeTag) {
          stack.length = k;
          break;
        }
      }
      continue;
    }

    const selfClosing = inner.endsWith("/");
    const clean = selfClosing ? inner.slice(0, -1).trim() : inner;
    const sp = clean.search(/\s/);
    const tagName = (sp === -1 ? clean : clean.slice(0, sp)).toLowerCase();
    const attrStr = sp === -1 ? "" : clean.slice(sp + 1);

    const el = new MockElement(tagName, ownerDocument);
    if (attrStr) {
      const attrs = parseAttributes(attrStr);
      for (const [k, v] of attrs.entries()) el.setAttribute(k, v);
    }
    stack[stack.length - 1].appendChild(el);

    if (RAW_TEXT_TAGS.has(tagName) && !selfClosing) {
      const closeRe = new RegExp(`</${tagName}\\s*>`, "i");
      const rest = src.slice(i);
      const cm = closeRe.exec(rest);
      if (cm) {
        el.textContent = rest.slice(0, cm.index);
        i += cm.index + cm[0].length;
      } else {
        el.textContent = rest;
        i = src.length;
      }
      continue;
    }

    if (!selfClosing && !VOID_TAGS.has(tagName)) {
      stack.push(el);
    }
  }

  return [...root.childNodes];
}

export class MockDocument {
  constructor(html = "") {
    this.nodeType = 9;
    this.nodeName = "#document";
    this.defaultView = null;
    this._listeners = new Map();
    this.documentElement = new MockElement("html", this);
    this.head = new MockElement("head", this);
    this.body = new MockElement("body", this);
    this.documentElement.appendChild(this.head);
    this.documentElement.appendChild(this.body);

    if (html) this._loadHtml(html);
  }

  _loadHtml(html) {
    const nodes = parseHtmlFragment(html, this);
    let htmlNode = null;
    for (const n of nodes) {
      if (n.nodeType === 1 && n.tagName === "HTML") {
        htmlNode = n;
        break;
      }
    }
    if (htmlNode) {
      const head = htmlNode.querySelector("head");
      const body = htmlNode.querySelector("body");
      this.documentElement = htmlNode;
      this.head = head || this.head;
      this.body = body || this.body;
    } else {
      this.body.childNodes = [];
      for (const n of nodes) this.body.appendChild(n);
    }
  }

  createElement(tag) {
    return new MockElement(tag, this);
  }
  createTextNode(text) {
    return new MockTextNode(text, this);
  }
  getElementById(id) {
    return this.documentElement.querySelector(`#${id}`);
  }
  querySelector(selector) {
    return this.documentElement.querySelector(selector);
  }
  querySelectorAll(selector) {
    return this.documentElement.querySelectorAll(selector);
  }
  addEventListener(type, listener, opts) {
    if (typeof listener !== "function") return;
    if (!this._listeners.has(type)) this._listeners.set(type, []);
    this._listeners.get(type).push({ listener, once: Boolean(opts && opts.once) });
  }
  removeEventListener(type, listener) {
    const list = this._listeners.get(type);
    if (!list) return;
    this._listeners.set(type, list.filter((e) => e.listener !== listener));
  }
  _invokeListeners(event) {
    const list = this._listeners.get(event.type);
    if (!list) return;
    for (const entry of list.slice()) {
      if (entry.once) this.removeEventListener(event.type, entry.listener);
      entry.listener.call(this, event);
      if (event.immediatePropagationStopped) break;
    }
  }
  dispatchEvent(event) {
    if (!event.target) event.target = this;
    event.currentTarget = this;
    this._invokeListeners(event);
    if (event.bubbles && !event.propagationStopped && this.defaultView) {
      event.currentTarget = this.defaultView;
      this.defaultView._invokeListeners(event);
    }
    return !event.defaultPrevented;
  }
}

export function createStatefulNativeStub(options = {}) {
  const initialConfig = {
    mode: "client",
    gatewayIp: "192.168.43.1",
    hasPairingSecret: false,
    pairingPending: false,
    gatewayReady: false,
    gatewayRunning: false,
    bluetoothMac: "AA:BB:CC:DD:EE:FF",
    transportPref: "auto",
    clientAlias: "Pixel 8",
    gatewayAlias: "Work SIM",
    defaultSimSlot: -1,
    confirmBeforeCall: false,
    upiApp: "gpay",
    autoPushUpi: true,
    autoCopyOtp: false,
    autoBootGateway: true,
    autoBootClient: false,
    linkState: "OFFLINE",
    btConnected: false,
    batteryOptIgnored: true,
    cameraGranted: true,
    btGranted: true,
    pairedBtDevices: [
      { name: "Work SIM", address: "AA:BB:CC:DD:EE:FF" },
      { name: "Backup Phone", address: "11:22:33:44:55:66" },
    ],
    localIp: "192.168.43.1",
    ...(options.config || {}),
  };

  const state = {
    config: { ...initialConfig },
    pinnedPayees: options.pinnedPayees ? [...options.pinnedPayees] : [],
    upiHistory: options.upiHistory ? [...options.upiHistory] : [],
    contacts: options.contacts ? [...options.contacts] : [
      { n: "Alice Rao", p: "+919876543210" },
      { n: "Bob Verma", p: "09811122334" },
    ],
    gatewayLogs: options.gatewayLogs ? [...options.gatewayLogs] : ["Gateway ready"],
    calls: [],
    copiedTexts: [],
    haptics: [],
    apiCalls: [],
    permissionsRequested: [],
    delayMs: options.delayMs ?? 0,
    apiResponder: options.apiResponder || null,
    detectedIp: options.detectedIp || "192.168.43.1",
    enrollment: options.enrollment || null,
  };

  let windowRef = null;
  const pendingTimers = new Set();

  function scheduleResult(reqId, resultObj, customDelayMs) {
    const delay = customDelayMs !== undefined ? customDelayMs : state.delayMs;
    const deliver = () => {
      if (windowRef && typeof windowRef.__onNativeResult === "function") {
        windowRef.__onNativeResult(reqId, typeof resultObj === "string" ? resultObj : JSON.stringify(resultObj));
      }
    };
    if (delay <= 0) {
      queueMicrotask(deliver);
    } else {
      const t = setTimeout(() => {
        pendingTimers.delete(t);
        deliver();
      }, delay);
      pendingTimers.add(t);
    }
  }

  function defaultApiHandler(method, apiPath, bodyObj) {
    if (apiPath === "/api/ping") {
      return { ok: true, device: state.config.gatewayAlias };
    }
    if (apiPath === "/api/state") {
      return {
        ok: true,
        sessionEpoch: "epoch-1",
        device: state.config.gatewayAlias,
        speakerOn: false,
        telemetry: { battery: 88, charging: true },
        sims: [
          { slotIndex: 0, subscriptionId: 1, carrierName: "Carrier one", number: "+919876543210" },
          { slotIndex: 1, subscriptionId: 2, carrierName: "Carrier two", number: "+919811122334" },
        ],
        sms: [],
        callLogs: [],
      };
    }
    if (apiPath === "/api/call/speaker") return { ok: true, speakerOn: !!bodyObj?.on };
    if (apiPath === "/api/upi/pay" || apiPath === "/api/sms/send" ||
        apiPath === "/api/call/dial" || apiPath === "/api/call/answer" || apiPath === "/api/call/end" ||
        apiPath === "/api/call/reject_sms" || apiPath === "/api/call/forward" ||
        apiPath === "/api/device/find") {
      return { ok: true };
    }
    return { ok: false, error: "Unknown endpoint" };
  }

  const native = {
    getConfig: () => JSON.stringify(state.config),
    saveConfig: (mode, gatewayIp, upiApp, autoPushUpi, autoCopyOtp, autoBootGateway) => {
      state.calls.push({ method: "saveConfig", args: [mode, gatewayIp, upiApp, autoPushUpi, autoCopyOtp, autoBootGateway] });
      Object.assign(state.config, { mode, gatewayIp, upiApp, autoPushUpi, autoCopyOtp, autoBootGateway });
    },
    saveConfigExt: (gatewayAlias, clientAlias, transportPref, bluetoothMac, defaultSimSlot, autoBootClient, confirmBeforeCall) => {
      state.calls.push({ method: "saveConfigExt", args: [gatewayAlias, clientAlias, transportPref, bluetoothMac,
        defaultSimSlot, autoBootClient, confirmBeforeCall] });
      Object.assign(state.config, { gatewayAlias, clientAlias, transportPref, bluetoothMac, defaultSimSlot, autoBootClient, confirmBeforeCall });
    },
    newEnrollment: () => state.config.gatewayReady
      ? `simbridge://join?ip=${state.config.localIp}&k=${"A".repeat(43)}&t=${"B".repeat(22)}`
      : "ERR:Gateway is starting",
    enrollGatewayAsync: (reqId, ip, pin, token) => {
      state.calls.push({ method: "enrollGatewayAsync", args: [reqId, ip, pin, token] });
      const response = state.enrollment ? state.enrollment(ip, pin, token) : { ok: true };
      if (response.ok) Object.assign(state.config, { gatewayIp: ip, hasPairingSecret: true, pairingPending: false });
      scheduleResult(reqId, response);
    },
    discardEnrollmentAsync: (reqId) => {
      state.calls.push({ method: "discardEnrollmentAsync", args: [reqId] });
      state.config.pairingPending = false;
      scheduleResult(reqId, { ok: true });
    },
    apiCallAsync: (reqId, method, apiPath, bodyJson) => {
      let bodyObj = null;
      try { bodyObj = bodyJson ? JSON.parse(bodyJson) : null; } catch { bodyObj = bodyJson; }
      const rec = { reqId, method, path: apiPath, bodyJson, body: bodyObj };
      state.apiCalls.push(rec);
      state.calls.push({ method: "apiCallAsync", args: [reqId, method, apiPath, bodyJson] });

      if (state.apiResponder) {
        const custom = state.apiResponder(rec, scheduleResult, defaultApiHandler);
        if (custom === "__DEFERRED__") return;
        if (custom !== undefined) {
          scheduleResult(reqId, custom);
          return;
        }
      }
      scheduleResult(reqId, defaultApiHandler(method, apiPath, bodyObj));
    },
    detectGatewayAsync: (reqId) => {
      state.calls.push({ method: "detectGatewayAsync", args: [reqId] });
      const res = typeof state.detectedIp === "function"
        ? state.detectedIp(reqId)
        : { ok: true, ip: state.detectedIp };
      if (res.ok) state.config.gatewayIp = res.ip;
      scheduleResult(reqId, res);
    },
    getPinnedPayees: () => JSON.stringify(state.pinnedPayees),
    savePinnedPayees: (json) => {
      state.calls.push({ method: "savePinnedPayees", args: [json] });
      state.pinnedPayees = JSON.parse(json || "[]");
    },
    getUpiHistory: () => JSON.stringify(state.upiHistory),
    saveUpiHistory: (json) => {
      state.calls.push({ method: "saveUpiHistory", args: [json] });
      state.upiHistory = JSON.parse(json || "[]");
    },
    getContactsJson: () => JSON.stringify(state.contacts),
    getGatewayLogs: () => JSON.stringify(state.gatewayLogs),
    getPairedBluetoothDevices: () => JSON.stringify(state.config.pairedBtDevices),
    isBatteryOptimized: () => !state.config.batteryOptIgnored,
    clearPendingUpi: () => { state.calls.push({ method: "clearPendingUpi", args: [] }); },
    clearPendingQrImage: () => { state.calls.push({ method: "clearPendingQrImage", args: [] }); },
    startGateway: () => { state.calls.push({ method: "startGateway", args: [] }); state.config.gatewayRunning = true; },
    stopGateway: () => { state.calls.push({ method: "stopGateway", args: [] }); state.config.gatewayRunning = state.config.gatewayReady = false; },
    startClientSync: () => { state.calls.push({ method: "startClientSync", args: [] }); state.config.clientRunning = true; },
    stopClientSync: () => { state.calls.push({ method: "stopClientSync", args: [] }); state.config.clientRunning = false; },
    copyText: (text) => {
      state.copiedTexts.push(String(text));
      state.calls.push({ method: "copyText", args: [text] });
    },
    haptic: (level) => {
      state.haptics.push(level);
      state.calls.push({ method: "haptic", args: [level] });
    },
    pickContact: () => { state.calls.push({ method: "pickContact", args: [] }); },
    openQrCamera: () => { state.calls.push({ method: "openQrCamera", args: [] }); },
    requestGatewayPermissions: () => {
      state.permissionsRequested.push("gateway");
      state.calls.push({ method: "requestGatewayPermissions", args: [] });
    },
    requestClientPermissions: () => {
      state.permissionsRequested.push("client");
      state.calls.push({ method: "requestClientPermissions", args: [] });
    },
    requestBluetoothPermissions: () => {
      state.permissionsRequested.push("bluetooth");
      state.calls.push({ method: "requestBluetoothPermissions", args: [] });
    },
    requestCameraPermission: () => {
      state.permissionsRequested.push("camera");
      state.calls.push({ method: "requestCameraPermission", args: [] });
    },
    openOverlaySettings: () => {
      state.permissionsRequested.push("overlay");
      state.calls.push({ method: "openOverlaySettings", args: [] });
    },
    requestBatteryOptimizationExemption: () => {
      state.permissionsRequested.push("battery");
      state.calls.push({ method: "requestBatteryOptimizationExemption", args: [] });
    },
  };

  return {
    native,
    state,
    attachWindow(win) {
      windowRef = win;
    },
    cleanup() {
      for (const t of pendingTimers) clearTimeout(t);
      pendingTimers.clear();
    },
  };
}

export async function createAppSandbox(options = {}) {
  const repoRoot = options.repoRoot || path.resolve(import.meta.dirname, "../..");
  const htmlPath = options.htmlPath || path.join(repoRoot, "assets", "index.html");
  const jsQrPath = options.jsQrPath || path.join(repoRoot, "assets", "jsQR.js");
  const appJsPath = options.appJsPath || path.join(repoRoot, "assets", "app.js");

  const html = options.html !== undefined ? options.html : fs.readFileSync(htmlPath, "utf8");
  const document = new MockDocument(html);
  const nativeRig = createStatefulNativeStub(options.nativeOptions);

  const intervalCalls = [];
  const activeIntervals = new Map();
  let nextTimerId = 1;
  const activeTimeouts = new Set();

  const windowListeners = new Map();
  const dialogs = [];

  class MockImage {
    constructor() {
      this.width = 0;
      this.height = 0;
      this.onload = null;
      this.onerror = null;
      this._src = "";
      this._rgba = null;
    }
    get src() {
      return this._src;
    }
    set src(val) {
      this._src = String(val || "");
      queueMicrotask(() => {
        try {
          if (this._src.startsWith("data:image/png")) {
            const decoded = decodePngDataUrl(this._src);
            this.width = decoded.width;
            this.height = decoded.height;
            this._rgba = decoded.data;
            if (typeof this.onload === "function") this.onload();
          } else {
            throw new Error("Unsupported image format in MockImage");
          }
        } catch (err) {
          if (typeof this.onerror === "function") this.onerror(err);
        }
      });
    }
  }

  class MockFileReader {
    constructor() {
      this.result = null;
      this.onload = null;
      this.onerror = null;
    }
    readAsDataURL(file) {
      queueMicrotask(() => {
        if (file && file.dataUrl) {
          this.result = file.dataUrl;
          if (typeof this.onload === "function") this.onload({ target: this });
        } else if (typeof this.onerror === "function") {
          this.onerror(new Error("Empty mock file"));
        }
      });
    }
  }

  const windowObj = {
    document,
    location: { href: "http://127.0.0.1:41234/tok123/index.html", origin: "http://127.0.0.1:41234", protocol: "http:" },
    navigator: {
      userAgent: "SimBridgeE2E/3.1.0",
      mediaDevices: {
        getUserMedia: async () => ({
          getTracks: () => [{ stop: () => {} }],
        }),
      },
      clipboard: {
        writeText: async (txt) => nativeRig.native.copyText(txt),
      },
    },
    Native: nativeRig.native,
    URL,
    URLSearchParams,
    TextEncoder,
    TextDecoder,
    Image: MockImage,
    FileReader: MockFileReader,
    Event: MockEvent,
    CustomEvent: MockEvent,
    atob: (b64) => Buffer.from(b64, "base64").toString("binary"),
    btoa: (str) => Buffer.from(str, "binary").toString("base64"),
    alert: (msg) => dialogs.push({ type: "alert", message: String(msg) }),
    confirm: (msg) => {
      dialogs.push({ type: "confirm", message: String(msg) });
      return options.confirmResult !== undefined ? Boolean(options.confirmResult) : true;
    },
    prompt: (msg, def) => {
      dialogs.push({ type: "prompt", message: String(msg) });
      return options.promptResult !== undefined ? options.promptResult : (def ?? "");
    },
    console,
    Math,
    Date,
    JSON,
    Promise,
    Uint8Array,
    Uint8ClampedArray,
    Int32Array,
    ArrayBuffer,
    setTimeout: (fn, ms, ...args) => {
      const id = nextTimerId++;
      const t = setTimeout(() => {
        activeTimeouts.delete(t);
        if (typeof fn === "function") fn(...args);
      }, Math.min(ms || 0, 125));
      activeTimeouts.add(t);
      return id;
    },
    clearTimeout: () => {},
    setInterval: (fn, ms, ...args) => {
      const id = nextTimerId++;
      const rec = { id, ms: Number(ms || 0), fnSrc: String(fn), active: true };
      intervalCalls.push(rec);
      activeIntervals.set(id, rec);
      return id;
    },
    clearInterval: (id) => {
      const rec = activeIntervals.get(id);
      if (rec) rec.active = false;
      activeIntervals.delete(id);
    },
    requestAnimationFrame: () => nextTimerId++,
    cancelAnimationFrame: () => {},
    addEventListener(type, listener, opts) {
      if (typeof listener !== "function") return;
      if (!windowListeners.has(type)) windowListeners.set(type, []);
      windowListeners.get(type).push({ listener, once: Boolean(opts && opts.once) });
    },
    removeEventListener(type, listener) {
      const list = windowListeners.get(type);
      if (!list) return;
      windowListeners.set(type, list.filter((e) => e.listener !== listener));
    },
    _invokeListeners(event) {
      const list = windowListeners.get(event.type);
      if (!list) return;
      for (const entry of list.slice()) {
        if (entry.once) this.removeEventListener(event.type, entry.listener);
        entry.listener.call(this, event);
        if (event.immediatePropagationStopped) break;
      }
    },
  };

  windowObj.window = windowObj;
  windowObj.self = windowObj;
  windowObj.globalThis = windowObj;
  document.defaultView = windowObj;
  nativeRig.attachWindow(windowObj);

  const context = vm.createContext(windowObj);

  const loadScript = (code, filename) => {
    vm.runInContext(code, context, { filename });
  };

  if (options.loadFiles !== false) {
    if (fs.existsSync(jsQrPath)) {
      loadScript(fs.readFileSync(jsQrPath, "utf8"), jsQrPath);
    }
    if (fs.existsSync(appJsPath)) {
      loadScript(fs.readFileSync(appJsPath, "utf8"), appJsPath);
    }
  }
  if (options.extraScript) {
    loadScript(options.extraScript, "inline-test.js");
  }

  async function flush(rounds = 6) {
    for (let i = 0; i < rounds; i++) {
      await new Promise((r) => setTimeout(r, 5));
    }
  }

  if (options.autoBoot !== false) {
    document.dispatchEvent(new MockEvent("DOMContentLoaded", { bubbles: true }));
    windowObj._invokeListeners(new MockEvent("load", { bubbles: false }));
    await flush();
  }

  return {
    window: windowObj,
    document,
    native: nativeRig,
    intervalCalls,
    activeIntervals,
    dialogs,
    loadScript,
    flush,
    emitBridgeEvent(type, payload) {
      if (typeof windowObj.onBridgeEvent !== "function") {
        throw new Error("window.onBridgeEvent is not defined");
      }
      windowObj.onBridgeEvent(type, typeof payload === "string" ? payload : JSON.stringify(payload));
    },
    destroy() {
      nativeRig.cleanup();
      for (const t of activeTimeouts) clearTimeout(t);
      activeTimeouts.clear();
    },
  };
}
