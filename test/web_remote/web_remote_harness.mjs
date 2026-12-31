import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

export const TEST_ROOT_DIR = path.resolve(__dirname, '..');
export const HTML_PATH = path.resolve(__dirname, '..', '..', 'res', 'raw', 'web_remote.html');

function safeFmt(v) {
  if (v && typeof v === 'object' && typeof v.tagName === 'string') {
    return `<${v.tagName}${v.id ? '#' + v.id : ''}>`;
  }
  try {
    return JSON.stringify(v);
  } catch (_) {
    return String(v);
  }
}

export function createTracker() {
  let passed = 0;
  let failed = 0;
  return {
    check(name, cond, detail = '') {
      if (cond) {
        passed++;
      } else {
        failed++;
        console.error(`  FAIL [${name}]${detail ? ': ' + detail : ''}`);
      }
    },
    checkEq(name, expected, actual) {
      const same = expected === actual;
      this.check(name, same, `expected=${safeFmt(expected)} actual=${safeFmt(actual)}`);
    },
    summary() {
      return { passed, failed };
    }
  };
}

export function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

export function padBytes(prefix, minLen = 64) {
  const out = new Uint8Array(Math.max(minLen, prefix.length));
  out.set(prefix, 0);
  return out.buffer;
}

class ClassList {
  constructor(initial = '') {
    this._set = new Set(String(initial || '').split(/\s+/).filter(Boolean));
  }
  add(...names) { names.forEach(n => { if (n) this._set.add(n); }); }
  remove(...names) { names.forEach(n => { this._set.delete(n); }); }
  contains(n) { return this._set.has(n); }
  toggle(n, force) {
    if (force === undefined) {
      if (this._set.has(n)) { this._set.delete(n); return false; }
      this._set.add(n);
      return true;
    }
    if (force) this._set.add(n); else this._set.delete(n);
    return !!force;
  }
  toString() { return Array.from(this._set).join(' '); }
}

// Faithful non-Array HTMLCollection (Array.isArray(el.children) === false!)
export class FakeHTMLCollection {
  constructor(backingArray) {
    this._list = backingArray;
    return new Proxy(this, {
      get(target, prop, receiver) {
        if (typeof prop === 'string' && /^\d+$/.test(prop)) {
          return target._list[Number(prop)];
        }
        if (prop === 'length') return target._list.length;
        if (prop === Symbol.iterator) {
          return function* () {
            for (let i = 0; i < target._list.length; i++) yield target._list[i];
          };
        }
        const val = Reflect.get(target, prop, receiver);
        return typeof val === 'function' ? val.bind(target) : val;
      },
      has(target, prop) {
        if (typeof prop === 'string' && /^\d+$/.test(prop)) {
          return Number(prop) < target._list.length;
        }
        return prop in target;
      }
    });
  }
  item(i) {
    return (i >= 0 && i < this._list.length) ? this._list[i] : null;
  }
}

export class FakeDocumentFragment {
  constructor() {
    this.tagName = '#DOCUMENT-FRAGMENT';
    this._children = [];
    this.children = new FakeHTMLCollection(this._children);
  }
  get nextSibling() {
    if (!this.parentNode || !this.parentNode._children) return null;
    const idx = this.parentNode._children.indexOf(this);
    return (idx >= 0 && idx + 1 < this.parentNode._children.length) ? this.parentNode._children[idx + 1] : null;
  }

  get previousSibling() {
    if (!this.parentNode || !this.parentNode._children) return null;
    const idx = this.parentNode._children.indexOf(this);
    return idx > 0 ? this.parentNode._children[idx - 1] : null;
  }

  appendChild(child) {
    if (child instanceof FakeDocumentFragment) {
      for (const c of child._children.slice()) {
        if (c.parentNode) c.parentNode.removeChild(c);
        c.parentNode = this;
        this._children.push(c);
      }
      return child;
    }
    if (child.parentNode) child.parentNode.removeChild(child);
    child.parentNode = this;
    this._children.push(child);
    return child;
  }

  insertBefore(child, refNode) {
    if (refNode === null || refNode === undefined) return this.appendChild(child);
    if (child instanceof FakeDocumentFragment) {
      for (const c of child._children.slice()) this.insertBefore(c, refNode);
      return child;
    }
    if (child === refNode) return child;
    if (child.parentNode) child.parentNode.removeChild(child);
    const idx = this._children.indexOf(refNode);
    child.parentNode = this;
    if (idx < 0) this._children.push(child);
    else this._children.splice(idx, 0, child);
    return child;
  }
  removeChild(child) {
    const idx = this._children.indexOf(child);
    if (idx >= 0) {
      this._children.splice(idx, 1);
      child.parentNode = null;
    }
    return child;
  }
}

export class FakeElement {
  constructor(tag, attrs = {}, text = '', securityLog = null) {
    this.tagName = tag.toUpperCase();
    this.id = attrs.id || '';
    this.type = attrs.type || '';
    this.attributes = new Map();
    this.dataset = {};
    this.classList = new ClassList(attrs.class || '');
    this.style = {
      _props: new Map(),
      setProperty(k, v) { this._props.set(String(k), String(v)); },
      getPropertyValue(k) { return this._props.get(String(k)) || ''; }
    };
    this._children = [];
    this.children = new FakeHTMLCollection(this._children);
    this._disabled = false;
    this.checked = false;
    this.open = attrs.open !== undefined;
    this.inert = false;
    this.title = attrs.title || '';
    this.value = attrs.value || '';
    this.min = attrs.min || '';
    this.max = attrs.max || '';
    this.files = [];
    this.download = '';
    this.parentNode = null;
    this.isContentEditable = false;
    this._href = attrs.href || '';
    this._src = attrs.src || '';
    this._textContent = text;
    this._listeners = new Map();
    this._securityLog = securityLog;
    this._onAnchorClick = null;
    this._doc = null;
    this._selected = false;
    this._scrolled = false;
    this._capturedPointer = null;
    this.onclick = null;

    for (const [k, v] of Object.entries(attrs)) {
      this.attributes.set(k, v);
      if (k.startsWith('data-')) {
        const camel = k.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase());
        this.dataset[camel] = v;
      }
    }
  }

  get isConnected() {
    if (!this._doc) return false;
    let cur = this;
    while (cur) {
      if (cur === this._doc.body) return true;
      const p = cur.parentNode;
      if (!p || !p._children || p._children.indexOf(cur) < 0) return false;
      cur = p;
    }
    return false;
  }

  get disabled() { return this._disabled; }
  set disabled(v) {
    const next = !!v;
    this._disabled = next;
    if (next && this._doc && this._doc.activeElement === this) {
      this._doc.activeElement = this._doc.body;
    }
  }

  get className() { return this.classList.toString(); }
  set className(v) { this.classList = new ClassList(String(v || '')); }

  get textContent() {
    if (this._children.length === 0) return this._textContent;
    return this._textContent + this._children.map(c => c.textContent).join('');
  }
  set textContent(v) {
    for (const child of this._children) child.parentNode = null;
    this._children.length = 0;
    this._textContent = v === null || v === undefined ? '' : String(v);
  }

  get innerHTML() { return this._textContent; }
  set innerHTML(v) {
    if (this._securityLog) this._securityLog.push(`FORBIDDEN innerHTML write on <${this.tagName}#${this.id}>: ${String(v).slice(0, 80)}`);
    throw new Error(`SecurityViolation: forbidden innerHTML assignment on <${this.tagName}>`);
  }
  set outerHTML(v) {
    if (this._securityLog) this._securityLog.push(`FORBIDDEN outerHTML write on <${this.tagName}>`);
    throw new Error(`SecurityViolation: forbidden outerHTML assignment on <${this.tagName}>`);
  }
  insertAdjacentHTML() {
    if (this._securityLog) this._securityLog.push(`FORBIDDEN insertAdjacentHTML on <${this.tagName}>`);
    throw new Error(`SecurityViolation: forbidden insertAdjacentHTML on <${this.tagName}>`);
  }

  get href() { return this._href; }
  set href(v) {
    const s = String(v || '');
    if (/^\s*javascript:/i.test(s)) {
      if (this._securityLog) this._securityLog.push(`FORBIDDEN javascript: href on <${this.tagName}>`);
      throw new Error('SecurityViolation: javascript: href');
    }
    this._href = s;
  }

  get src() { return this._src; }
  set src(v) {
    const s = String(v || '');
    if (/^\s*javascript:/i.test(s)) {
      if (this._securityLog) this._securityLog.push(`FORBIDDEN javascript: src on <${this.tagName}>`);
      throw new Error('SecurityViolation: javascript: src');
    }
    this._src = s;
    this.attributes.set('src', s);
  }

  get nextSibling() {
    if (!this.parentNode || !this.parentNode._children) return null;
    const idx = this.parentNode._children.indexOf(this);
    return (idx >= 0 && idx + 1 < this.parentNode._children.length) ? this.parentNode._children[idx + 1] : null;
  }

  get previousSibling() {
    if (!this.parentNode || !this.parentNode._children) return null;
    const idx = this.parentNode._children.indexOf(this);
    return idx > 0 ? this.parentNode._children[idx - 1] : null;
  }

  appendChild(child) {
    if (child instanceof FakeDocumentFragment) {
      for (const c of child._children.slice()) {
        if (c.parentNode) c.parentNode.removeChild(c);
        c.parentNode = this;
        this._children.push(c);
      }
      return child;
    }
    if (child.parentNode) child.parentNode.removeChild(child);
    child.parentNode = this;
    this._children.push(child);
    return child;
  }

  insertBefore(child, refNode) {
    if (refNode === null || refNode === undefined) return this.appendChild(child);
    if (child instanceof FakeDocumentFragment) {
      for (const c of child._children.slice()) this.insertBefore(c, refNode);
      return child;
    }
    if (child === refNode) return child;
    if (child.parentNode) child.parentNode.removeChild(child);
    const idx = this._children.indexOf(refNode);
    child.parentNode = this;
    if (idx < 0) this._children.push(child);
    else this._children.splice(idx, 0, child);
    return child;
  }

  removeChild(child) {
    const idx = this._children.indexOf(child);
    if (idx >= 0) {
      this._children.splice(idx, 1);
      child.parentNode = null;
    }
    return child;
  }

  remove() {
    if (this.parentNode) this.parentNode.removeChild(this);
  }

  setAttribute(k, v) {
    const key = String(k);
    const val = String(v);
    if (/^on/i.test(key)) {
      if (this._securityLog) this._securityLog.push(`FORBIDDEN event handler attribute ${key}`);
      throw new Error(`SecurityViolation: forbidden inline event attribute ${key}`);
    }
    this.attributes.set(key, val);
    if (key === 'id') this.id = val;
    if (key === 'class') this.className = val;
    if (key === 'title') this.title = val;
    if (key.startsWith('data-')) {
      const camel = key.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase());
      this.dataset[camel] = val;
    }
  }
  getAttribute(k) { return this.attributes.has(k) ? this.attributes.get(k) : null; }
  removeAttribute(k) {
    const key = String(k);
    this.attributes.delete(key);
    if (key === 'src') this._src = '';
  }
  focus() { if (this._doc) this._doc.activeElement = this; }
  select() { this._selected = true; }
  scrollIntoView() { this._scrolled = true; }
  setPointerCapture(id) { this._capturedPointer = id; }
  getBoundingClientRect() { return { left: 0, top: 0, width: 200, height: 180 }; }

  addEventListener(evt, fn, opts) {
    const capture = opts === true || !!(opts && opts.capture);
    if (!this._listeners.has(evt)) this._listeners.set(evt, []);
    this._listeners.get(evt).push({ fn, capture });
  }

  dispatchEvent(evt) {
    const e = Object.assign({
      target: this,
      defaultPrevented: false,
      _stopped: false,
      _immStopped: false,
      preventDefault() { this.defaultPrevented = true; },
      stopPropagation() { this._stopped = true; },
      stopImmediatePropagation() { this._immStopped = true; this._stopped = true; }
    }, evt);
    const list = (this._listeners.get(e.type) || []).slice();
    for (const item of list.filter(x => x.capture)) {
      if (e._immStopped) break;
      item.fn(e);
    }
    if (!e._immStopped) {
      for (const item of list.filter(x => !x.capture)) {
        if (e._immStopped) break;
        item.fn(e);
      }
    }
    return !e.defaultPrevented;
  }

  async click() {
    if (this.disabled) return;
    if (this.tagName === 'A' && typeof this._onAnchorClick === 'function') {
      this._onAnchorClick({ href: this._href, download: this.download });
    }
    const evt = {
      type: 'click',
      target: this,
      currentTarget: this,
      defaultPrevented: false,
      _stopped: false,
      _immStopped: false,
      preventDefault() { this.defaultPrevented = true; },
      stopPropagation() { this._stopped = true; },
      stopImmediatePropagation() { this._immStopped = true; this._stopped = true; }
    };
    const pathNodes = [];
    for (let cur = this; cur; cur = cur.parentNode) pathNodes.push(cur);
    for (let i = pathNodes.length - 1; i >= 0; i--) {
      if (evt._stopped) break;
      const node = pathNodes[i];
      evt.currentTarget = node;
      const caps = (node._listeners && node._listeners.get('click') || []).filter(x => x.capture);
      for (const item of caps) {
        if (evt._immStopped) break;
        await item.fn(evt);
      }
      if (evt._immStopped) break;
    }
    let ret;
    if (!evt._immStopped && !evt._stopped) {
      evt.currentTarget = this;
      if (typeof this.onclick === 'function') ret = await this.onclick(evt);
      const tgtBub = (this._listeners && this._listeners.get('click') || []).filter(x => !x.capture);
      for (const item of tgtBub) {
        if (evt._immStopped) break;
        const r = await item.fn(evt);
        if (ret === undefined && r !== undefined) ret = r;
      }
      for (let i = 1; i < pathNodes.length; i++) {
        if (evt._stopped || evt._immStopped) break;
        const anc = pathNodes[i];
        evt.currentTarget = anc;
        if (typeof anc.onclick === 'function') {
          const r = await anc.onclick(evt);
          if (ret === undefined && r !== undefined) ret = r;
        }
        const ancBub = (anc._listeners && anc._listeners.get('click') || []).filter(x => !x.capture);
        for (const item of ancBub) {
          if (evt._immStopped) break;
          const r = await item.fn(evt);
          if (ret === undefined && r !== undefined) ret = r;
        }
      }
    }
    return ret;
  }
}

const VOID_TAGS = new Set(['input', 'img', 'meta', 'link', 'br', 'hr', 'source']);
const TRACKED_TAGS = new Set([
  'div', 'span', 'button', 'input', 'select', 'option', 'h1', 'h2', 'h3', 'p',
  'strong', 'code', 'a', 'img', 'label', 'header', 'main', 'nav', 'details',
  'summary', 'pre', 'progress'
]);

function parseAttributes(rawAttrStr) {
  const attrs = {};
  const re = /([a-zA-Z0-9:-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?/g;
  let m;
  while ((m = re.exec(rawAttrStr)) !== null) {
    attrs[m[1]] = m[2] ?? m[3] ?? m[4] ?? '';
  }
  return attrs;
}

const MAX_HTML_TEMPLATE_CACHE = 4;
const htmlTemplateCache = new Map();
const MAX_SCRIPT_CACHE = 4;
const scriptCache = new Map();
const MAX_SELECTOR_CACHE = 128;
const selectorCache = new Map();

function buildHtmlTemplate(htmlSource) {
  const cached = htmlTemplateCache.get(htmlSource);
  if (cached) return cached;

  const headMetas = [];
  const headMatch = /<head\b[^>]*>([\s\S]*?)<\/head>/i.exec(htmlSource);
  if (headMatch) {
    const metaRe = /<meta\b([^>]*)>/gi;
    let mm;
    while ((mm = metaRe.exec(headMatch[1])) !== null) {
      headMetas.push(parseAttributes(mm[1]));
    }
  }

  const bodyMatch = /<body\b[^>]*>([\s\S]*?)<\/body>/i.exec(htmlSource);
  const bodyHtml = (bodyMatch ? bodyMatch[1] : htmlSource)
    .replace(/<script[\s\S]*?<\/script>/gi, '')
    .replace(/<style[\s\S]*?<\/style>/gi, '');

  const rootNode = { tag: 'body', attrs: {}, text: '', children: [] };
  const byIdNode = new Map();
  const stack = [rootNode];
  const tokenRe = /<\/?([a-zA-Z0-9]+)\b([^>]*)>/g;
  let m;
  let lastIdx = 0;
  while ((m = tokenRe.exec(bodyHtml)) !== null) {
    const between = bodyHtml.slice(lastIdx, m.index);
    if (between && stack.length > 1) {
      const top = stack[stack.length - 1];
      const decoded = between.replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&').replace(/&#160;|&nbsp;/g, ' ');
      if (top.tag === 'pre') {
        top.text += decoded;
      } else {
        const collapsed = decoded.replace(/\s+/g, ' ');
        if (collapsed.trim() && top.children.length === 0) {
          top.text = top.text ? (top.text + collapsed) : collapsed;
        }
      }
    }
    lastIdx = tokenRe.lastIndex;
    const raw = m[0];
    const tag = m[1].toLowerCase();
    if (!TRACKED_TAGS.has(tag)) continue;
    if (raw.startsWith('</')) {
      for (let i = stack.length - 1; i >= 1; i--) {
        if (stack[i].tag === tag) {
          stack.length = i;
          break;
        }
      }
      continue;
    }
    const attrs = parseAttributes(m[2]);
    const node = { tag, attrs, text: '', children: [] };
    stack[stack.length - 1].children.push(node);
    if (attrs.id) byIdNode.set(attrs.id, node);
    const selfClose = VOID_TAGS.has(tag) || raw.endsWith('/>');
    if (!selfClose) stack.push(node);
  }

  for (const id of ['snipCurl', 'snipHa', 'snipMd']) {
    const pm = new RegExp(`<pre[^>]*id="${id}"[^>]*>([\\s\\S]*?)<\\/pre>`, 'i').exec(bodyHtml);
    if (pm && byIdNode.has(id)) {
      byIdNode.get(id).text = pm[1].replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
    }
  }

  const tpl = { rootNode, headMetas };
  if (htmlTemplateCache.size >= MAX_HTML_TEMPLATE_CACHE) {
    htmlTemplateCache.delete(htmlTemplateCache.keys().next().value);
  }
  htmlTemplateCache.set(htmlSource, tpl);
  return tpl;
}

function getCompiledScript(scriptSource) {
  let compiled = scriptCache.get(scriptSource);
  if (compiled) return compiled;
  compiled = new vm.Script(scriptSource, { filename: 'web_remote.html' });
  if (scriptCache.size >= MAX_SCRIPT_CACHE) {
    scriptCache.delete(scriptCache.keys().next().value);
  }
  scriptCache.set(scriptSource, compiled);
  return compiled;
}

function compileSelectorParts(selector) {
  let compiled = selectorCache.get(selector);
  if (compiled) return compiled;
  compiled = [];
  for (const rawPart of selector.split(',')) {
    const s = rawPart.trim();
    if (!s) continue;
    const idM = /^#([a-z0-9_-]+)$/i.exec(s);
    if (idM) { compiled.push({ kind: 'id', id: idM[1] }); continue; }
    const attrM = /^([a-z0-9]+)\[([a-z0-9-]+)(?:="([^"]*)")?\]$/i.exec(s);
    if (attrM) {
      compiled.push({ kind: 'attr', tag: attrM[1].toUpperCase(), attr: attrM[2], val: attrM[3] });
      continue;
    }
    const clsM = /^\.([a-z0-9_-]+)$/i.exec(s);
    if (clsM) { compiled.push({ kind: 'cls', cls: clsM[1] }); continue; }
    if (/^[a-z0-9]+$/i.test(s)) { compiled.push({ kind: 'tag', tag: s.toUpperCase() }); continue; }
    compiled.push({ kind: 'none' });
  }
  if (selectorCache.size >= MAX_SELECTOR_CACHE) {
    selectorCache.delete(selectorCache.keys().next().value);
  }
  selectorCache.set(selector, compiled);
  return compiled;
}

function matchCompiledPart(el, part) {
  switch (part.kind) {
    case 'id': return el.id === part.id;
    case 'attr':
      if (el.tagName !== part.tag || !el.attributes.has(part.attr)) return false;
      return part.val === undefined || el.getAttribute(part.attr) === part.val;
    case 'cls': return el.classList.contains(part.cls);
    case 'tag': return el.tagName === part.tag;
    default: return false;
  }
}

export function extractElementsFromHtml(htmlSource, securityLog) {
  const { rootNode } = buildHtmlTemplate(htmlSource);
  const byId = new Map();
  const allElements = [];
  const bodyEl = new FakeElement('body', {}, '', securityLog);

  function instantiate(node, parentEl) {
    for (let i = 0; i < node.children.length; i++) {
      const childNode = node.children[i];
      const el = new FakeElement(childNode.tag, childNode.attrs, childNode.text, securityLog);
      parentEl.appendChild(el);
      allElements.push(el);
      if (el.id) byId.set(el.id, el);
      if (childNode.children.length > 0) instantiate(childNode, el);
    }
  }
  instantiate(rootNode, bodyEl);

  const sleepSel = byId.get('sleepSel');
  if (sleepSel) sleepSel.value = '0';
  const wpSourceSel = byId.get('wpSourceSel');
  if (wpSourceSel) wpSourceSel.value = 'ALL';
  const clockStyleSel = byId.get('clockStyleSel');
  if (clockStyleSel) clockStyleSel.value = 'THIN';
  for (let i = 0; i < allElements.length; i++) {
    const el = allElements[i];
    if (el.tagName === 'BUTTON' && el.attributes.has('data-snip') && !el.textContent) el.textContent = 'Копировать';
  }
  return { bodyEl, byId, allElements };
}

export function extractScriptFromHtml(htmlSource) {
  const matches = [...htmlSource.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/gi)];
  return matches.map(m => m[1]);
}

export function makeJsonResponse(status, obj, headersMap = {}) {
  const lowerHeaders = new Map();
  for (const [k, v] of Object.entries(headersMap || {})) {
    lowerHeaders.set(String(k).toLowerCase(), String(v));
  }
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: {
      get(name) {
        const key = String(name || '').toLowerCase();
        return lowerHeaders.has(key) ? lowerHeaders.get(key) : null;
      }
    },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); }
  };
}

export function makeRawTextResponse(status, rawText, headersMap = {}) {
  const lowerHeaders = new Map();
  for (const [k, v] of Object.entries(headersMap || {})) {
    lowerHeaders.set(String(k).toLowerCase(), String(v));
  }
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: {
      get(name) {
        const key = String(name || '').toLowerCase();
        return lowerHeaders.has(key) ? lowerHeaders.get(key) : null;
      }
    },
    async json() { return JSON.parse(rawText); },
    async text() { return rawText; }
  };
}

export function makeBlobResponse(status, bytes, type = 'image/png') {
  const buf = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get() { return null; } },
    async blob() { return new Blob([buf], { type }); },
    async json() { throw new SyntaxError('Not JSON'); },
    async text() { return ''; }
  };
}

export function sampleValidStatus(overrides = {}) {
  return Object.assign({
    ok: true,
    version: '3.2.2',
    bridgeAvailable: true,
    nightActive: false,
    nightLabel: 'Авто (22:00–07:00)',
    sleepActive: true,
    sleepBadge: '30м',
    weatherCity: 'Казань',
    weatherSummary: '+4° · Ясно',
    wolMac: 'AA:BB:CC:DD:EE:FF',
    wallpaperSource: 'ALL',
    volume: { level: 9, max: 15, muted: false },
    telemetry: {
      ssid: 'Home5G',
      ip: '192.168.50.50',
      rssi: -52,
      linkSpeedMbps: 433,
      socTempC: 54.3,
      cpuGov: 'interactive',
      cpuFreqMhz: 1416,
      gpuFreqMhz: 400,
      memAvailMb: 2800,
      memTotalMb: 3918,
      storageAvailMb: 19456,
      storageTotalMb: 23552,
      uptimeSec: 7380,
      torrServeUp: true
    },
    apps: [
      { package: 'org.smarttube.stable', label: 'SmartTube', virtual: false },
      { package: 'com.will.ambienthome.shortcut.wol', label: 'Включить ПК', virtual: true }
    ],
    allApps: [
      { package: 'org.smarttube.stable', label: 'SmartTube', virtual: false, pinned: true, hidden: false },
      { package: 'ru.kinopoisk.tv', label: 'Кинопоиск', virtual: false, pinned: false, hidden: false },
      { package: 'com.will.ambienthome', label: 'Ambient Home', virtual: false, pinned: false, hidden: false },
      { package: 'com.hidden.app', label: 'HiddenApp', virtual: false, pinned: false, hidden: true }
    ],
    layout: {
      dockOrder: ['org.smarttube.stable', 'ru.kinopoisk.tv'],
      pinned: ['org.smarttube.stable'],
      hidden: ['com.hidden.app']
    },
    displayModes: [
      { w: 1920, h: 1080, fps: 60 },
      { w: 1920, h: 1080, fps: 24 },
      { w: 1920, h: 1080, fps: 120 },
      { w: 1920, h: 1080, fps: 24 }
    ],
    usb: [
      { id: 'public:8,1', label: 'USB Flash' }
    ]
  }, overrides);
}

export function walkTree(el, visitor) {
  visitor(el);
  for (const child of el.children) walkTree(child, visitor);
}

export function createHarness(htmlSource, scriptSource, opts = {}) {
  const securityLog = [];
  const { bodyEl, byId, allElements } = extractElementsFromHtml(htmlSource, securityLog);
  const fetchCalls = [];
  const confirmCalls = [];
  const createdElements = [];
  const createdUrls = new Map();
  const revokedUrls = [];
  const downloadClicks = [];
  const docListeners = new Map();
  const winListeners = new Map();
  const scheduledTimers = new Map();
  let nextTimerId = 1;
  let nextBlobId = 1;

  const lsBacking = new Map(Object.entries(opts.initialStorage || {}));
  const ssBacking = new Map(Object.entries(opts.initialSessionStorage || {}));
  const vibrateCalls = [];
  const makeStorage = backing => ({
    getItem(k) {
      if (opts.throwStorage) throw new Error('SecurityError: storage denied');
      return backing.has(k) ? backing.get(k) : null;
    },
    setItem(k, v) {
      if (opts.throwStorage) throw new Error('QuotaExceededError: storage denied');
      backing.set(String(k), String(v));
    },
    removeItem(k) {
      if (opts.throwStorage) throw new Error('SecurityError: storage denied');
      backing.delete(String(k));
    }
  });
  const localStorage = makeStorage(lsBacking);
  const sessionStorage = makeStorage(ssBacking);

  const headElements = [];
  const { headMetas } = buildHtmlTemplate(htmlSource);
  for (let i = 0; i < headMetas.length; i++) {
    const mel = new FakeElement('meta', headMetas[i], '', securityLog);
    headElements.push(mel);
    if (mel.id) byId.set(mel.id, mel);
  }
  const docEl = new FakeElement('html', { lang: 'ru' }, '', securityLog);

  const document = {
    documentElement: docEl,
    body: bodyEl,
    activeElement: null,
    visibilityState: opts.visibilityState || 'visible',
    getElementById(id) {
      return byId.get(id) || null;
    },
    createElement(tag) {
      const el = new FakeElement(tag, {}, '', securityLog);
      el._doc = document;
      el._onAnchorClick = info => downloadClicks.push(info);
      createdElements.push(el);
      return el;
    },
    createElementNS(_ns, tag) {
      const el = new FakeElement(tag, {}, '', securityLog);
      el._doc = document;
      createdElements.push(el);
      return el;
    },
    createDocumentFragment() {
      return new FakeDocumentFragment();
    },
    querySelector(selector) {
      const parts = compileSelectorParts(selector);
      for (let i = 0; i < headElements.length; i++) {
        const el = headElements[i];
        for (let j = 0; j < parts.length; j++) if (matchCompiledPart(el, parts[j])) return el;
      }
      for (let i = 0; i < allElements.length; i++) {
        const el = allElements[i];
        for (let j = 0; j < parts.length; j++) if (matchCompiledPart(el, parts[j])) return el;
      }
      return null;
    },
    querySelectorAll(selector) {
      const parts = compileSelectorParts(selector);
      const res = [];
      for (let i = 0; i < allElements.length; i++) {
        const el = allElements[i];
        for (let j = 0; j < parts.length; j++) {
          if (matchCompiledPart(el, parts[j])) { res.push(el); break; }
        }
      }
      return res;
    },
    addEventListener(evt, fn) {
      if (!docListeners.has(evt)) docListeners.set(evt, []);
      docListeners.get(evt).push(fn);
    },
    removeEventListener(evt, fn) {
      const fns = docListeners.get(evt);
      if (!fns) return;
      const idx = fns.indexOf(fn);
      if (idx >= 0) fns.splice(idx, 1);
    },
    dispatchEvent(evt) {
      const fns = (docListeners.get(evt.type) || []).slice();
      for (const fn of fns) fn(evt);
    },
    write() {
      securityLog.push('FORBIDDEN document.write called');
      throw new Error('SecurityViolation: document.write');
    }
  };
  if (typeof opts.execCommand === 'function') document.execCommand = opts.execCommand;
  bodyEl._doc = document;
  allElements.forEach(el => { el._doc = document; });

  const fetchImpl = async (url, init = {}) => {
    const call = {
      url,
      method: init.method || 'GET',
      headers: Object.assign({}, init.headers || {}),
      body: init.body,
      cache: init.cache,
      signal: init.signal || null
    };
    fetchCalls.push(call);
    if (opts.fetchHandler) {
      return await opts.fetchHandler(call, fetchCalls.length);
    }
    return makeJsonResponse(200, { ok: true });
  };

  const timers = {
    setTimeout(fn, ms) {
      const id = nextTimerId++;
      scheduledTimers.set(id, { fn, ms: Number(ms) || 0 });
      return id;
    },
    clearTimeout(id) {
      scheduledTimers.delete(id);
    },
    fireAll(predicate = () => true) {
      const entries = [...scheduledTimers.entries()].filter(([, t]) => predicate(t));
      for (const [id, t] of entries) {
        if (!scheduledTimers.has(id)) continue;
        scheduledTimers.delete(id);
        t.fn();
      }
    },
    count() { return scheduledTimers.size; },
    list() { return [...scheduledTimers.values()]; }
  };

  class FakeURL extends globalThis.URL {
    static createObjectURL(blob) {
      const u = `blob:mock-${nextBlobId++}`;
      createdUrls.set(u, blob);
      return u;
    }
    static revokeObjectURL(u) {
      revokedUrls.push(String(u));
    }
  }

  const windowObj = {
    addEventListener(evt, fn) {
      if (!winListeners.has(evt)) winListeners.set(evt, []);
      winListeners.get(evt).push(fn);
    },
    removeEventListener(evt, fn) {
      const fns = winListeners.get(evt);
      if (!fns) return;
      const idx = fns.indexOf(fn);
      if (idx >= 0) fns.splice(idx, 1);
    },
    dispatchEvent(evt) {
      const fns = (winListeners.get(evt.type) || []).slice();
      for (const fn of fns) fn(evt);
    }
  };

  const navigatorObj = {
    onLine: opts.onLine !== undefined ? !!opts.onLine : true,
    vibrate(ms) { vibrateCalls.push(ms); return true; },
    clipboard: ('clipboard' in opts) ? opts.clipboard : { async writeText() {} }
  };

  const mmState = Object.assign({
    reducedMotion: !!opts.reducedMotion,
    coarsePointer: !!opts.coarsePointer,
    mobileViewport: !!opts.mobileViewport,
    standalone: !!opts.standalone
  }, opts.matchMediaState || {});
  const mmLists = [];
  const evalMediaQuery = q => {
    const s = String(q || '').replace(/\s+/g, '');
    if (s.includes('prefers-reduced-motion')) return !!mmState.reducedMotion;
    if (s.includes('pointer:coarse')) return !!mmState.coarsePointer;
    if (s.includes('max-width:899px')) return !!mmState.mobileViewport;
    if (s.includes('display-mode:standalone')) return !!mmState.standalone;
    return false;
  };
  const matchMediaFn = q => {
    const listeners = [];
    const mql = {
      media: String(q || ''),
      get matches() { return evalMediaQuery(q); },
      addEventListener(ev, fn) { if (ev === 'change' && typeof fn === 'function') listeners.push(fn); },
      removeEventListener(ev, fn) { const i = listeners.indexOf(fn); if (i >= 0) listeners.splice(i, 1); },
      _notify() { for (const fn of listeners.slice()) fn({ matches: mql.matches, media: mql.media }); }
    };
    mmLists.push(mql);
    return mql;
  };
  windowObj.matchMedia = matchMediaFn;
  if (opts.location) windowObj.location = opts.location;

  const sandbox = {
    window: windowObj,
    document,
    localStorage,
    sessionStorage,
    navigator: navigatorObj,
    ...(opts.location ? { location: opts.location } : {}),
    ...(opts.disableSegmenter ? { Intl: {} } : {}),
    ...(opts.XMLHttpRequest ? { XMLHttpRequest: opts.XMLHttpRequest } : {}),
    ...(opts.BroadcastChannel ? { BroadcastChannel: opts.BroadcastChannel } : {}),
    ...(opts.requestAnimationFrame ? {
      requestAnimationFrame: opts.requestAnimationFrame,
      cancelAnimationFrame: opts.cancelAnimationFrame || (() => {})
    } : {}),
    matchMedia: matchMediaFn,
    fetch: fetchImpl,
    AbortController: globalThis.AbortController,
    URL: FakeURL,
    Blob: globalThis.Blob,
    TextEncoder: globalThis.TextEncoder,
    TextDecoder: globalThis.TextDecoder,
    confirm(msg) {
      confirmCalls.push(String(msg));
      return opts.confirmResult !== undefined ? opts.confirmResult : true;
    },
    setTimeout: timers.setTimeout,
    clearTimeout: timers.clearTimeout,
    console,
    Date: opts.Date || Date,
    Math,
    Number,
    String,
    Boolean,
    Array,
    Object,
    Set,
    Map,
    RegExp,
    JSON,
    Promise,
    Error,
    TypeError,
    Uint8Array,
    ArrayBuffer
  };

  const ctx = vm.createContext(sandbox);
  const compiled = getCompiledScript(scriptSource);
  compiled.runInContext(ctx);

  return {
    byId,
    allElements,
    createdElements,
    createdUrls,
    revokedUrls,
    downloadClicks,
    window: windowObj,
    document,
    navigator: navigatorObj,
    sandbox,
    fetchCalls,
    confirmCalls,
    vibrateCalls,
    lsBacking,
    ssBacking,
    securityLog,
    timers,
    mmState,
    notifyMediaQueries: () => { for (const m of mmLists) m._notify(); },
    $: id => byId.get(id),
    flushMicrotasks: async () => {
      for (let i = 0; i < 12; i++) await Promise.resolve();
    }
  };
}

export function loadWebRemoteHtml() {
  const rawBytes = fs.readFileSync(HTML_PATH);
  const html = rawBytes.toString('utf8');
  return { rawBytes, html, scripts: extractScriptFromHtml(html) };
}
