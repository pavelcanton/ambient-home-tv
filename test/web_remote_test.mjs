#!/usr/bin/env node
/**
 * Independent hard Node VM + minimal DOM + Fetch security & protocol test suite
 * for launcher/res/raw/web_remote.html (zero external npm dependencies).
 *
 * Verifies:
 * 1. Strict HTML/CSP/offline hygiene & zero dangerous DOM/JS sinks (innerHTML, eval, inline handlers)
 * 2. Real markup extraction + execution in an isolated Node vm context per test
 * 3. Adversarial XSS & injection across all dynamic fields (apps, telemetry, weather, USB, messages)
 * 4. Auth lifecycle (PIN validation, 401 session reset, 429 lockout, 403 LAN-only, offline & timeout recovery)
 * 5. Exact HTTP protocol headers & JSON/binary payloads for every control (D-pad, volume, media, text,
 *    quick actions, sleep timer, AFR, USB eject, wallpaper upload, config, logout)
 * 6. Corrupt / non-JSON / hostile server responses (500 HTML, empty, truncated JSON, JSON null/array/primitive,
 *    null telemetry fields, non-array lists) never crash UI or render "undefined"/"null dBm"
 */

import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const HTML_PATH = path.resolve(__dirname, '..', 'res', 'raw', 'web_remote.html');

let passed = 0;
let failed = 0;

function check(name, cond, detail = '') {
  if (cond) {
    passed++;
  } else {
    failed++;
    console.error(`  FAIL [${name}]${detail ? ': ' + detail : ''}`);
  }
}

function checkEq(name, expected, actual) {
  const same = expected === actual;
  check(name, same, `expected=${JSON.stringify(expected)} actual=${JSON.stringify(actual)}`);
}

// -----------------------------------------------------------------------------
// Minimal faithful DOM + HTML parser for web_remote.html (with XSS traps!)
// -----------------------------------------------------------------------------

class ClassList {
  constructor(initial = '') {
    this._set = new Set(initial.split(/\s+/).filter(Boolean));
  }
  add(...names) { names.forEach(n => { if (n) this._set.add(n); }); }
  remove(...names) { names.forEach(n => this._set.delete(n)); }
  contains(n) { return this._set.has(n); }
  toggle(n, force) {
    if (force === undefined) {
      if (this._set.has(n)) { this._set.delete(n); return false; }
      this._set.add(n); return true;
    }
    if (force) this._set.add(n); else this._set.delete(n);
    return !!force;
  }
  toString() { return Array.from(this._set).join(' '); }
}

class FakeElement {
  constructor(tag, attrs = {}, text = '', securityLog = null) {
    this.tagName = tag.toUpperCase();
    this.id = attrs.id || '';
    this.type = attrs.type || '';
    this.attributes = new Map();
    this.dataset = {};
    this.classList = new ClassList(attrs.class || '');
    this.style = {};
    this.children = [];
    this.disabled = false;
    this.title = attrs.title || '';
    this.value = attrs.value || '';
    this.files = [];
    this._textContent = text;
    this._listeners = new Map();
    this._securityLog = securityLog;
    this.onclick = null;

    for (const [k, v] of Object.entries(attrs)) {
      this.attributes.set(k, v);
      if (k.startsWith('data-')) {
        const camel = k.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase());
        this.dataset[camel] = v;
      }
    }
  }

  get className() { return this.classList.toString(); }
  set className(v) { this.classList = new ClassList(String(v || '')); }

  get textContent() {
    if (this.children.length === 0) return this._textContent;
    return this._textContent + this.children.map(c => c.textContent).join('');
  }
  set textContent(v) {
    this.children = [];
    this._textContent = v === null || v === undefined ? '' : String(v);
  }

  // Hard XSS trap: ANY write to innerHTML/outerHTML/insertAdjacentHTML fails the test!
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

  appendChild(child) {
    this.children.push(child);
    return child;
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

  addEventListener(evt, fn) {
    if (!this._listeners.has(evt)) this._listeners.set(evt, []);
    this._listeners.get(evt).push(fn);
  }

  dispatchEvent(evt) {
    const fns = this._listeners.get(evt.type) || [];
    for (const fn of fns) fn(evt);
  }

  async click() {
    if (this.disabled) return;
    if (typeof this.onclick === 'function') {
      return await this.onclick({ target: this, preventDefault() {} });
    }
  }
}

function parseAttributes(rawAttrStr) {
  const attrs = {};
  const re = /([a-zA-Z0-9:-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?/g;
  let m;
  while ((m = re.exec(rawAttrStr)) !== null) {
    attrs[m[1]] = m[2] ?? m[3] ?? m[4] ?? '';
  }
  return attrs;
}

function extractElementsFromHtml(htmlSource, securityLog) {
  const withoutScriptStyle = htmlSource
    .replace(/<script[\s\S]*?<\/script>/gi, '')
    .replace(/<style[\s\S]*?<\/style>/gi, '');
  const byId = new Map();
  const allElements = [];

  const tagRe = /<(div|span|button|input|select|option|h1|h2|h3|p|strong|code)\b([^>]*)>/gi;
  let m;
  while ((m = tagRe.exec(withoutScriptStyle)) !== null) {
    const tag = m[1].toLowerCase();
    const attrs = parseAttributes(m[2]);
    const el = new FakeElement(tag, attrs, '', securityLog);
    allElements.push(el);
    if (el.id) byId.set(el.id, el);
  }
  // Initialize select default value to first option ('0')
  const sleepSel = byId.get('sleepSel');
  if (sleepSel) sleepSel.value = '0';
  return { byId, allElements };
}

function extractScriptFromHtml(htmlSource) {
  const matches = [...htmlSource.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/gi)];
  return matches.map(m => m[1]);
}

function createHarness(htmlSource, scriptSource, opts = {}) {
  const securityLog = [];
  const { byId, allElements } = extractElementsFromHtml(htmlSource, securityLog);
  const fetchCalls = [];
  const confirmCalls = [];
  const createdElements = [];
  const scheduledTimers = new Map();
  let nextTimerId = 1;

  const lsBacking = new Map(Object.entries(opts.initialStorage || {}));
  const localStorage = {
    getItem(k) {
      if (opts.throwStorage) throw new Error('SecurityError: storage denied');
      return lsBacking.has(k) ? lsBacking.get(k) : null;
    },
    setItem(k, v) {
      if (opts.throwStorage) throw new Error('QuotaExceededError: storage denied');
      lsBacking.set(String(k), String(v));
    },
    removeItem(k) {
      if (opts.throwStorage) throw new Error('SecurityError: storage denied');
      lsBacking.delete(String(k));
    }
  };

  function matchSimpleSelector(el, sel) {
    const s = sel.trim();
    const m = /^([a-z0-9]+)\[([a-z0-9-]+)\]$/i.exec(s);
    if (!m) return false;
    return el.tagName === m[1].toUpperCase() && el.attributes.has(m[2]);
  }

  const document = {
    getElementById(id) {
      return byId.get(id) || null;
    },
    createElement(tag) {
      const el = new FakeElement(tag, {}, '', securityLog);
      createdElements.push(el);
      return el;
    },
    querySelectorAll(selector) {
      const parts = selector.split(',').map(p => p.trim()).filter(Boolean);
      return allElements.filter(el => parts.some(p => matchSimpleSelector(el, p)));
    },
    write() {
      securityLog.push('FORBIDDEN document.write called');
      throw new Error('SecurityViolation: document.write');
    }
  };

  const fetchImpl = async (url, init = {}) => {
    const call = {
      url,
      method: init.method || 'GET',
      headers: Object.assign({}, init.headers || {}),
      body: init.body,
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
        scheduledTimers.delete(id);
        t.fn();
      }
    },
    count() { return scheduledTimers.size; }
  };

  const sandbox = {
    document,
    localStorage,
    fetch: fetchImpl,
    AbortController: globalThis.AbortController,
    confirm(msg) {
      confirmCalls.push(String(msg));
      return opts.confirmResult !== undefined ? opts.confirmResult : true;
    },
    setTimeout: timers.setTimeout,
    clearTimeout: timers.clearTimeout,
    console,
    Date,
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
  const compiled = new vm.Script(scriptSource, { filename: 'web_remote.html' });
  compiled.runInContext(ctx);

  return {
    byId,
    allElements,
    createdElements,
    fetchCalls,
    confirmCalls,
    lsBacking,
    securityLog,
    timers,
    $: id => byId.get(id),
    flushMicrotasks: async () => {
      for (let i = 0; i < 12; i++) await Promise.resolve();
    }
  };
}

function makeJsonResponse(status, obj) {
  return {
    ok: status >= 200 && status < 300,
    status,
    async json() { return obj; },
    async text() { return JSON.stringify(obj); }
  };
}

function makeRawTextResponse(status, rawText) {
  return {
    ok: status >= 200 && status < 300,
    status,
    async json() { return JSON.parse(rawText); },
    async text() { return rawText; }
  };
}

function sampleValidStatus(overrides = {}) {
  return Object.assign({
    ok: true,
    version: '3.1.0',
    bridgeAvailable: true,
    nightActive: false,
    nightLabel: 'Авто (22:00–07:00)',
    sleepActive: true,
    sleepBadge: '30м',
    weatherCity: 'Казань',
    weatherSummary: '+4° · Ясно',
    wolMac: 'AA:BB:CC:DD:EE:FF',
    telemetry: {
      ssid: 'Home5G',
      ip: '192.168.1.50',
      rssi: -52,
      socTempC: 54.3,
      cpuFreqMhz: 1416,
      gpuFreqMhz: 400,
      memAvailMb: 2800,
      memTotalMb: 3918,
      uptimeSec: 7380
    },
    apps: [
      { package: 'org.smarttube.stable', label: 'SmartTube', virtual: false },
      { package: 'com.will.ambienthome.shortcut.wol', label: 'Включить ПК', virtual: true }
    ],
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

function walkTree(el, visitor) {
  visitor(el);
  for (const child of el.children) walkTree(child, visitor);
}

// -----------------------------------------------------------------------------
// Test Suites
// -----------------------------------------------------------------------------

async function runAllTests() {
  const rawBytes = fs.readFileSync(HTML_PATH);
  const html = rawBytes.toString('utf8');

  // === 1. Static HTML, Encoding, Offline & CSP Hygiene ===
  check('web_remote.html has no UTF-8 BOM', !(rawBytes[0] === 0xEF && rawBytes[1] === 0xBB && rawBytes[2] === 0xBF));
  check('web_remote.html uses LF only (no CRLF)', !html.includes('\r\n'));
  check('starts with <!doctype html>', /^<!doctype html>/i.test(html.trimStart()));
  check('has UTF-8 charset meta', /<meta\s+charset="utf-8">/i.test(html));
  check('zero external http/https/protocol-relative script/link/img resources', !/<(script|link|img|iframe)\b[^>]+(src|href)\s*=\s*["']?(https?:)?\/\//i.test(html));

  const scripts = extractScriptFromHtml(html);
  checkEq('exactly 1 inline <script> block', 1, scripts.length);
  const scriptSrc = scripts[0] || '';

  // Static check: zero dangerous HTML/JS sinks
  const htmlWithoutScript = html.replace(/<script[\s\S]*?<\/script>/gi, '');
  check('HTML markup has zero inline on*= handlers', !/\son[a-z]+\s*=/i.test(htmlWithoutScript));
  check('HTML markup has zero javascript: URIs', !/javascript\s*:/i.test(htmlWithoutScript));
  check('JS has zero innerHTML/outerHTML/insertAdjacentHTML', !/\b(innerHTML|outerHTML|insertAdjacentHTML)\b/.test(scriptSrc));
  check('JS has zero eval/Function/document.write', !/\b(eval\s*\(|new\s+Function\b|document\.write\s*\()/.test(scriptSrc));
  check('JS has zero string-arg setTimeout/setInterval', !/\bset(Timeout|Interval)\s*\(\s*['"`]/.test(scriptSrc));

  let syntaxOk = false;
  try {
    new vm.Script(scriptSrc, { filename: 'web_remote.html' });
    syntaxOk = true;
  } catch (e) {
    check('JS syntax compiles cleanly in Node vm', false, e.message);
  }
  check('JS syntax compiles cleanly in Node vm', syntaxOk);

  // === 2. Adversarial XSS & Injection Suite ===
  {
    const xssPayloads = [
      '<img src=x onerror=alert(1)>',
      '"><script>evil()</script>',
      '\' onclick="alert(1)" autofocus x=\'',
      'javascript:alert(1)',
      '\u0000\r\n"\\</script><svg onload=alert(1)>',
      '\u202Eevil\u202C Привет 🔥 ' + 'A'.repeat(480)
    ];

    const hostileStatus = sampleValidStatus({
      nightLabel: xssPayloads[0],
      sleepActive: true,
      sleepBadge: xssPayloads[1],
      weatherCity: xssPayloads[2],
      weatherSummary: xssPayloads[3],
      wolMac: xssPayloads[4],
      telemetry: {
        ssid: xssPayloads[0],
        ip: xssPayloads[1],
        rssi: -50,
        socTempC: 50.1,
        cpuFreqMhz: 1200,
        gpuFreqMhz: 300,
        memAvailMb: 1000,
        memTotalMb: 2000,
        uptimeSec: 3660
      },
      apps: xssPayloads.map((p, i) => ({
        package: `com.evil.pkg${i}`,
        label: p,
        virtual: false
      })),
      usb: [
        { id: 'public:8,1', label: xssPayloads[0] },
        { id: 'public:8,2', label: xssPayloads[5] }
      ]
    });

    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, hostileStatus);
        return makeJsonResponse(200, { ok: true, message: xssPayloads[1] });
      }
    });
    await h.flushMicrotasks();

    checkEq('XSS test: zero security trap violations', 0, h.securityLog.length);
    check('XSS test: appWrap visible after login', !h.$('appWrap').classList.contains('hidden'));
    check('XSS test: telNet preserves literal <img...> as textContent', h.$('telNet').textContent.includes(xssPayloads[0]));
    check('XSS test: telMeta preserves literal <script> & javascript: as textContent',
      h.$('telMeta').textContent.includes(xssPayloads[1]) && h.$('telMeta').textContent.includes(xssPayloads[3]));

    // Walk ALL dynamically created elements: zero <script>/<img>/<svg>, zero on* attributes
    const badTags = [];
    const badAttrs = [];
    for (const root of [h.$('appsBox'), h.$('usbRow'), h.$('afrRow')]) {
      walkTree(root, el => {
        if (['SCRIPT', 'IMG', 'SVG', 'IFRAME', 'OBJECT'].includes(el.tagName)) badTags.push(el.tagName);
        for (const k of el.attributes.keys()) {
          if (/^on/i.test(k)) badAttrs.push(k);
        }
      });
    }
    checkEq('XSS test: zero injected HTML elements created', 0, badTags.length);
    checkEq('XSS test: zero inline event attributes created', 0, badAttrs.length);
    checkEq('XSS test: all 6 XSS apps rendered as safe buttons', 6, h.$('appsBox').children.length);
    checkEq('XSS test: 500-char RTL/Unicode app label preserved literally', xssPayloads[5], h.$('appsBox').children[5].children[0].textContent);
    checkEq('XSS test: aria-label preserves text safely', 'Остановить ' + xssPayloads[0], h.$('appsBox').children[0].children[1].getAttribute('aria-label'));

    // Click XSS app launch button -> JSON payload properly escaped & toast safe
    await h.$('appsBox').children[1].children[0].click();
    await h.flushMicrotasks();
    const launchCall = h.fetchCalls.find(c => c.url === '/api/launch');
    check('XSS test: clicking XSS app triggers POST /api/launch', !!launchCall);
    checkEq('XSS test: launch JSON parses cleanly', 'com.evil.pkg1', JSON.parse(launchCall.body).package);
    check('XSS test: toast receives literal textContent', h.$('toast').textContent.includes(xssPayloads[1]));
    checkEq('XSS test: still zero security violations after click', 0, h.securityLog.length);
  }

  // === 3. Auth Lifecycle, 401/403/429 Lockout, Offline & Timeout Recovery ===
  {
    let serverMode = 'ok';
    const h = createHarness(html, scriptSrc, {
      fetchHandler: async (call) => {
        if (serverMode === 'offline') throw new TypeError('Failed to fetch');
        if (serverMode === '401') return makeJsonResponse(401, { ok: false, error: 'unauthorized' });
        if (serverMode === '429') return makeJsonResponse(429, { ok: false, error: 'rate_limited' });
        if (serverMode === '403') return makeJsonResponse(403, { ok: false, error: 'forbidden' });
        if (serverMode === 'hang') {
          return await new Promise((_, reject) => {
            if (call.signal) {
              call.signal.addEventListener('abort', () => {
                const err = new Error('The operation was aborted');
                err.name = 'AbortError';
                reject(err);
              });
            }
          });
        }
        return makeJsonResponse(200, sampleValidStatus());
      }
    });

    // Initial state without PIN
    check('initial: loginCard visible', !h.$('loginCard').classList.contains('hidden'));
    check('initial: appWrap hidden', h.$('appWrap').classList.contains('hidden'));
    checkEq('initial: 0 fetch calls without saved PIN', 0, h.fetchCalls.length);

    // Invalid PINs rejected client-side (0 fetches)
    for (const badPin of ['', '12345', 'abcdef', '1234567', '12 345']) {
      h.$('pinInput').value = badPin;
      await h.$('pinBtn').click();
      checkEq(`bad PIN '${badPin}' shows validation error`, 'Нужно 6 цифр', h.$('loginErr').textContent);
    }
    checkEq('invalid PINs triggered 0 network fetches', 0, h.fetchCalls.length);

    // 429 lockout on login screen
    serverMode = '429';
    h.$('pinInput').value = '123456';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    check('429 login shows Russian rate-limit lockout text', h.$('loginErr').textContent.includes('15 секунд'), h.$('loginErr').textContent);
    check('429 does NOT persist unverified PIN', !h.lsBacking.has('ambient_home_pin_v3'));
    check('429 stays on loginCard', !h.$('loginCard').classList.contains('hidden'));

    // 403 LAN-only rejection on login screen
    serverMode = '403';
    h.$('pinInput').value = '123456';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    check('403 shows localized LAN-only error (not raw code)', h.$('loginErr').textContent !== 'forbidden' && h.$('loginErr').textContent.length > 10, h.$('loginErr').textContent);

    // 401 wrong PIN on login screen
    serverMode = '401';
    h.$('pinInput').value = '111111';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    checkEq('401 clears pinInput', '', h.$('pinInput').value);
    check('401 shows unauthorized message', h.$('loginErr').textContent.includes('PIN'));

    // Valid PIN login succeeds
    serverMode = 'ok';
    h.$('pinInput').value = '739104';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    check('valid login hides loginCard', h.$('loginCard').classList.contains('hidden'));
    check('valid login shows appWrap', !h.$('appWrap').classList.contains('hidden'));
    checkEq('valid login persists PIN to localStorage', '739104', h.lsBacking.get('ambient_home_pin_v3'));
    checkEq('status request sent X-Auth-Token', '739104', h.fetchCalls[h.fetchCalls.length - 1].headers['X-Auth-Token']);

    // Network offline error during in-app refresh -> keeps PIN & recovers when online
    serverMode = 'offline';
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    checkEq('offline refresh shows toast', 'Нет связи с ТВ', h.$('toast').textContent);
    checkEq('offline error does NOT wipe saved PIN', '739104', h.lsBacking.get('ambient_home_pin_v3'));
    check('offline error keeps appWrap visible', !h.$('appWrap').classList.contains('hidden'));

    // Network recovery
    serverMode = 'ok';
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    check('network recovery reloads telemetry', h.$('telNet').textContent.includes('Home5G'));

    // Fetch timeout (AbortController) on hanging upload MUST recover & re-enable wpUploadBtn!
    serverMode = 'hang';
    h.$('wpFile').files = [{
      name: '../../evil_photo.PNG',
      size: 128,
      async arrayBuffer() { return new Uint8Array(128).buffer; }
    }];
    const uploadPromise = h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    checkEq('upload disables wpUploadBtn while in-flight', true, h.$('wpUploadBtn').disabled);
    // Fire scheduled abort timer
    check('fetch scheduled an abort timeout timer', h.timers.count() > 0);
    h.timers.fireAll();
    await uploadPromise;
    await h.flushMicrotasks();
    checkEq('timeout re-enables wpUploadBtn', false, h.$('wpUploadBtn').disabled);
    checkEq('timeout restores wpUploadBtn label', 'Загрузить', h.$('wpUploadBtn').textContent);
    check('timeout shows Russian timeout error', h.$('toast').textContent.includes('время ожидания'), h.$('toast').textContent);

    // Mid-session 401 (e.g., PIN rotated on TV) resets to login & wipes localStorage
    serverMode = '401';
    const okBtn = h.allElements.find(e => e.dataset.key === '23');
    await okBtn.click();
    await h.flushMicrotasks();
    check('mid-session 401 returns to loginCard', !h.$('loginCard').classList.contains('hidden'));
    check('mid-session 401 hides appWrap', h.$('appWrap').classList.contains('hidden'));
    check('mid-session 401 wipes localStorage PIN', !h.lsBacking.has('ambient_home_pin_v3'));
  }

  // Tampered non-digit PIN in localStorage must NOT auto-fire wasted auth request
  {
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: 'abcdef' }
    });
    await h.flushMicrotasks();
    checkEq('tampered non-digit localStorage PIN sends 0 auto-requests', 0, h.fetchCalls.length);
  }

  // Restricted storage (SecurityError) must NOT crash PWA startup or login
  {
    let crashed = false;
    try {
      const h = createHarness(html, scriptSrc, {
        throwStorage: true,
        fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
      });
      h.$('pinInput').value = '739104';
      await h.$('pinBtn').click();
      await h.flushMicrotasks();
      check('restricted localStorage still logs in cleanly in-memory', !h.$('appWrap').classList.contains('hidden'));
    } catch (e) {
      crashed = true;
      check('restricted localStorage does not crash', false, e.message);
    }
    check('restricted localStorage startup & login never threw', !crashed);
  }

  // === 4. Bridge Mode OFF vs ON + Exact Protocol Payloads for EVERY Control ===
  {
    // 4a. Unrooted mode (bridgeAvailable = false)
    const hOff = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: false }))
    });
    await hOff.flushMicrotasks();
    checkEq('bridge=false badge text', 'Без root-моста', hOff.$('badge').textContent);
    check('bridge=false shows unrootedBanner', !hOff.$('unrootedBanner').classList.contains('hidden'));
    check('bridge=false shows dpadLock & pasteLock',
      !hOff.$('dpadLock').classList.contains('hidden') && !hOff.$('pasteLock').classList.contains('hidden'));
    const keyBtnsOff = hOff.allElements.filter(e => e.attributes.has('data-key'));
    checkEq('web_remote.html has all 13 D-pad/nav/volume/media buttons', 13, keyBtnsOff.length);
    check('bridge=false disables ALL 13 key buttons', keyBtnsOff.every(b => b.disabled === true));
    const bridgeActBtnsOff = hOff.allElements.filter(e => e.attributes.has('data-bridge'));
    checkEq('web_remote.html has 2 bridge-only action buttons (hdmi_sleep/wake)', 2, bridgeActBtnsOff.length);
    check('bridge=false disables HDMI sleep/wake buttons', bridgeActBtnsOff.every(b => b.disabled === true));
    checkEq('bridge=false disables textInput & sendTextBtn', true, hOff.$('textInput').disabled && hOff.$('sendTextBtn').disabled);
    check('bridge=false hides AFR & USB rows',
      hOff.$('afrRow').classList.contains('hidden') && hOff.$('usbRow').classList.contains('hidden'));
    check('bridge=false omits kill buttons on apps', hOff.$('appsBox').children.every(w => w.children.length === 1));

    // 4b. Rooted bridge mode ON: test EVERY control payload & header
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '654321' },
      confirmResult: true,
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
        return makeJsonResponse(200, { ok: true, message: 'done' });
      }
    });
    await h.flushMicrotasks();
    checkEq('bridge=true badge text', 'Bridge OK', h.$('badge').textContent);
    check('bridge=true hides unrootedBanner', h.$('unrootedBanner').classList.contains('hidden'));

    // Every single one of the 13 data-key buttons
    const expectedKeys = [19, 21, 23, 22, 20, 4, 3, 82, 85, 25, 164, 24, 87];
    const keyBtns = h.allElements.filter(e => e.attributes.has('data-key'));
    for (const btn of keyBtns) {
      h.fetchCalls.length = 0;
      await btn.click();
      await h.flushMicrotasks();
      checkEq(`key btn ${btn.dataset.key} sent 1 request`, 1, h.fetchCalls.length);
      const c = h.fetchCalls[0];
      checkEq(`key btn ${btn.dataset.key} POST /api/key`, 'POST /api/key', `${c.method} ${c.url}`);
      checkEq(`key btn ${btn.dataset.key} X-Auth-Token`, '654321', c.headers['X-Auth-Token']);
      checkEq(`key btn ${btn.dataset.key} Content-Type`, 'application/json', c.headers['Content-Type']);
      checkEq(`key btn ${btn.dataset.key} body.code`, Number(btn.dataset.key), JSON.parse(c.body).code);
    }
    const actualKeys = keyBtns.map(b => Number(b.dataset.key));
    check('all 13 expected Android keycodes present in markup', expectedKeys.every(k => actualKeys.includes(k)));

    // Text input (empty skipped; non-empty sent & cleared; Enter key works)
    h.fetchCalls.length = 0;
    h.$('textInput').value = '';
    await h.$('sendTextBtn').click();
    checkEq('empty text input sends 0 requests', 0, h.fetchCalls.length);
    h.$('textInput').value = 'Привет, 4K кино!';
    h.$('textInput').dispatchEvent({ type: 'keydown', key: 'Enter', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('text Enter POST /api/text', 'POST /api/text', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
    checkEq('text payload exact Cyrillic', 'Привет, 4K кино!', JSON.parse(h.fetchCalls[0].body).text);
    checkEq('textInput cleared after success', '', h.$('textInput').value);

    // Quick action buttons (night_toggle, next_wallpaper, ambient_now, wol, hdmi_sleep, hdmi_wake)
    const actBtns = h.allElements.filter(e => e.attributes.has('data-act'));
    checkEq('6 quick action buttons present', 6, actBtns.length);
    for (const btn of actBtns) {
      h.fetchCalls.length = 0;
      await btn.click();
      await h.flushMicrotasks();
      checkEq(`act ${btn.dataset.act} POST /api/action`, 'POST /api/action', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
      checkEq(`act ${btn.dataset.act} payload`, btn.dataset.act, JSON.parse(h.fetchCalls[0].body).action);
    }

    // Sleep timer
    h.fetchCalls.length = 0;
    h.$('sleepSel').value = '60';
    await h.$('sleepBtn').click();
    await h.flushMicrotasks();
    checkEq('sleepBtn POST /api/action', 'POST /api/action', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
    checkEq('sleepBtn payload action', 'sleep_timer', JSON.parse(h.fetchCalls[0].body).action);
    checkEq('sleepBtn payload minutes=60', 60, JSON.parse(h.fetchCalls[0].body).minutes);

    // App kill button: present for real app, ABSENT for virtual WoL shortcut!
    checkEq('real app has 2 buttons (launch + kill)', 2, h.$('appsBox').children[0].children.length);
    checkEq('virtual WoL shortcut has only 1 button (no kill)', 1, h.$('appsBox').children[1].children.length);
    h.fetchCalls.length = 0;
    await h.$('appsBox').children[0].children[1].click();
    await h.flushMicrotasks();
    checkEq('force-stop prompted confirm()', 1, h.confirmCalls.length);
    checkEq('force-stop POST /api/forcestop', 'POST /api/forcestop', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
    checkEq('force-stop payload package', 'org.smarttube.stable', JSON.parse(h.fetchCalls[0].body).package);

    // AFR row: deduplicated, filtered to {24,25,30,50,60}, sorted + prepended 0 (AFR Авто, 24 Гц, 60 Гц)
    const afrButtons = h.$('afrRow').children;
    checkEq('AFR rendered 3 buttons (Auto, 24, 60 — 120 filtered, dup 24 removed)', 3, afrButtons.length);
    checkEq('AFR button 0 label', 'AFR Авто', afrButtons[0].textContent);
    checkEq('AFR button 1 label', '24 Гц', afrButtons[1].textContent);
    checkEq('AFR button 2 label', '60 Гц', afrButtons[2].textContent);
    h.fetchCalls.length = 0;
    await afrButtons[1].click();
    await h.flushMicrotasks();
    checkEq('AFR click sends action=afr fps=24', JSON.stringify({ action: 'afr', fps: 24 }), h.fetchCalls[0].body);

    // USB eject button
    const usbButtons = h.$('usbRow').children;
    checkEq('USB rendered 1 eject button', 1, usbButtons.length);
    h.fetchCalls.length = 0;
    await usbButtons[0].click();
    await h.flushMicrotasks();
    checkEq('USB click sends action=usb_eject volume=public:8,1', JSON.stringify({ action: 'usb_eject', volume: 'public:8,1' }), h.fetchCalls[0].body);

    // Wallpaper upload validation (missing, 0B, >10MB -> 0 requests; valid PNG with traversal filename -> sanitized X-Filename)
    h.fetchCalls.length = 0;
    h.$('wpFile').files = [];
    await h.$('wpUploadBtn').click();
    h.$('wpFile').files = [{ name: 'empty.jpg', size: 0, async arrayBuffer() { return new ArrayBuffer(0); } }];
    await h.$('wpUploadBtn').click();
    h.$('wpFile').files = [{ name: 'huge.jpg', size: 10 * 1024 * 1024 + 1, async arrayBuffer() { return new ArrayBuffer(0); } }];
    await h.$('wpUploadBtn').click();
    checkEq('invalid wallpaper uploads sent 0 requests', 0, h.fetchCalls.length);

    const pngBuf = new Uint8Array([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]).buffer;
    h.$('wpFile').files = [{ name: '../../evil/photo.PNG', size: 8, async arrayBuffer() { return pngBuf; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    checkEq('valid wallpaper upload POST /api/wallpaper', 'POST /api/wallpaper', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
    checkEq('wallpaper Content-Type octet-stream', 'application/octet-stream', h.fetchCalls[0].headers['Content-Type']);
    check('wallpaper X-Filename sanitized to ^web_\\d+\\.png$', /^web_\d+\.png$/.test(h.fetchCalls[0].headers['X-Filename']), h.fetchCalls[0].headers['X-Filename']);
    checkEq('wallpaper body is raw ArrayBuffer', pngBuf, h.fetchCalls[0].body);
    checkEq('wpUploadBtn restored enabled after upload', false, h.$('wpUploadBtn').disabled);

    // Settings config (weatherCity + wolMac)
    h.fetchCalls.length = 0;
    h.$('cityIn').value = '  Новосибирск  ';
    await h.$('saveCityBtn').click();
    await h.flushMicrotasks();
    checkEq('saveCity POST /api/config', JSON.stringify({ weatherCity: 'Новосибирск' }), h.fetchCalls[0].body);

    h.fetchCalls.length = 0;
    h.$('macIn').value = ' 11:22:33:44:55:66 ';
    await h.$('saveMacBtn').click();
    await h.flushMicrotasks();
    checkEq('saveMac POST /api/config', JSON.stringify({ wolMac: '11:22:33:44:55:66' }), h.fetchCalls[0].body);

    // Logout
    await h.$('logoutBtn').click();
    check('logout hides appWrap & shows loginCard', h.$('appWrap').classList.contains('hidden') && !h.$('loginCard').classList.contains('hidden'));
    check('logout removes localStorage PIN', !h.lsBacking.has('ambient_home_pin_v3'));
  }

  // === 5. Corrupt / Non-JSON / Hostile Server Responses Never Crash UI ===
  {
    const corruptCases = [
      ['500 HTML page', makeRawTextResponse(500, '<html><body><h1>500 Internal Error</h1></body></html>')],
      ['200 empty body', makeRawTextResponse(200, '')],
      ['200 truncated JSON', makeRawTextResponse(200, '{"ok":true,"telemetry":{"ip":"192')],
      ['200 JSON null', makeRawTextResponse(200, 'null')],
      ['200 JSON array', makeRawTextResponse(200, '[]')],
      ['200 JSON primitive string', makeRawTextResponse(200, '"hello"')],
      ['200 JSON primitive number', makeRawTextResponse(200, '12345')]
    ];

    for (const [label, resp] of corruptCases) {
      let threw = false;
      try {
        const h = createHarness(html, scriptSrc, {
          fetchHandler: async () => resp
        });
        h.$('pinInput').value = '739104';
        await h.$('pinBtn').click();
        await h.flushMicrotasks();
        check(`corrupt [${label}] does NOT falsely log into appWrap`, h.$('appWrap').classList.contains('hidden'));
        check(`corrupt [${label}] shows error on loginErr`, h.$('loginErr').textContent.length > 0, h.$('loginErr').textContent);
      } catch (e) {
        threw = true;
        check(`corrupt [${label}] did not crash`, false, e.message);
      }
      check(`corrupt [${label}] completed with 0 uncaught errors`, !threw);
    }

    // Hostile/malformed valid JSON objects (null telemetry fields, non-array lists, null elements, missing labels)
    const hostileObjects = [
      {
        ok: true,
        bridgeAvailable: true,
        telemetry: null,
        apps: 'not-an-array',
        displayModes: 42,
        usb: { broken: true },
        weatherSummary: '+5° · Ясно',
        sleepActive: true
      },
      {
        ok: true,
        bridgeAvailable: true,
        telemetry: { ssid: '', ip: '192.168.1.50', rssi: null, socTempC: 'hot', uptimeSec: -10 },
        apps: [null, undefined, 'bad', { package: 'com.ok.app', label: 'ValidApp' }],
        displayModes: [null, { fps: 24 }, { fps: 'bad' }, { fps: 60 }],
        usb: [null, { id: 'public:8,1' }, { id: 'public:8,2', label: 'Drive2' }]
      }
    ];

    for (let i = 0; i < hostileObjects.length; i++) {
      let threw = false;
      try {
        const h = createHarness(html, scriptSrc, {
          fetchHandler: async () => makeJsonResponse(200, hostileObjects[i])
        });
        h.$('pinInput').value = '739104';
        await h.$('pinBtn').click();
        await h.flushMicrotasks();
        check(`hostile status #${i} rendered without crash`, !h.$('appWrap').classList.contains('hidden'));
        check(`hostile status #${i} telNet never contains 'null dBm'`, !h.$('telNet').textContent.includes('null'), h.$('telNet').textContent);
        check(`hostile status #${i} telMeta never contains 'undefined'`, !h.$('telMeta').textContent.includes('undefined'), h.$('telMeta').textContent);
        check(`hostile status #${i} usbRow never contains 'undefined'`, !h.$('usbRow').textContent.includes('undefined'), h.$('usbRow').textContent);
      } catch (e) {
        threw = true;
        check(`hostile status #${i} did not throw`, false, e.message);
      }
      check(`hostile status #${i} completed with 0 uncaught errors`, !threw);
    }

    // Null files property on wpFile must not crash wpUploadBtn
    {
      let threw = false;
      try {
        const h = createHarness(html, scriptSrc, {
          initialStorage: { ambient_home_pin_v3: '739104' },
          fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
        });
        await h.flushMicrotasks();
        h.$('wpFile').files = null;
        await h.$('wpUploadBtn').click();
        check('null wpFile.files shows toast safely', h.$('toast').textContent.includes('JPEG'));
      } catch (e) {
        threw = true;
        check('null wpFile.files does not throw', false, e.message);
      }
      check('null wpFile.files completed cleanly', !threw);
    }
  }

  // === 6. Wave-1 Harsh Async Races: Post-Logout Ghost Re-Login, Out-of-Order Status, Stale 401, withBusy, Body Abort ===
  {
    function deferred() {
      let resolve, reject;
      const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
      return { promise, resolve, reject };
    }

    // 6a. Post-logout pending setTimeout refresh MUST be cancelled (0 orphaned requests / 401 strikes)
    {
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
          return makeJsonResponse(200, { ok: true, message: 'night_updated' });
        }
      });
      await h.flushMicrotasks();
      h.fetchCalls.length = 0;
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      checkEq('night_toggle toast localized via OK_MAP', 'Ночной режим обновлён', h.$('toast').textContent);
      await h.$('logoutBtn').click();
      h.fetchCalls.length = 0;
      h.timers.fireAll();
      await h.flushMicrotasks();
      checkEq('post-logout refreshTimer cancelled -> 0 orphaned requests', 0, h.fetchCalls.length);
      checkEq('logout clears cityIn/macIn/textInput', '', h.$('cityIn').value + h.$('macIn').value + h.$('textInput').value);
    }

    // 6b. Post-logout in-flight loadStatus MUST NOT ghost re-login
    {
      let pendingRefresh = null;
      let statusCount = 0;
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async () => {
          statusCount++;
          if (statusCount === 1) return makeJsonResponse(200, sampleValidStatus());
          pendingRefresh = deferred();
          return await pendingRefresh.promise;
        }
      });
      await h.flushMicrotasks();
      const refreshP = h.$('refreshBtn').click();
      await h.flushMicrotasks();
      checkEq('refreshBtn disabled while in-flight', true, h.$('refreshBtn').disabled);
      await h.$('logoutBtn').click();
      pendingRefresh.resolve(makeJsonResponse(200, sampleValidStatus()));
      await refreshP;
      await h.flushMicrotasks();
      check('in-flight status after logout does NOT ghost re-login', h.$('appWrap').classList.contains('hidden') && !h.$('loginCard').classList.contains('hidden'));
      checkEq('refreshBtn re-enabled after settle', false, h.$('refreshBtn').disabled);
    }

    // 6c. Out-of-order loadStatus: slow req1 MUST NOT overwrite fresh req2
    {
      const d1 = deferred();
      const d2 = deferred();
      let calls = 0;
      const h = createHarness(html, scriptSrc, {
        fetchHandler: async () => {
          calls++;
          if (calls === 1) return await d1.promise;
          return await d2.promise;
        }
      });
      h.$('pinInput').value = '739104';
      const p1 = h.$('pinBtn').click();
      await h.flushMicrotasks();
      // Trigger a second loadStatus while first is still in flight (via refreshBtn)
      const p2 = h.$('refreshBtn').click();
      await h.flushMicrotasks();
      d2.resolve(makeJsonResponse(200, sampleValidStatus({ telemetry: { ssid: 'FreshNet', ip: '10.0.0.2', rssi: -45 } })));
      await p2;
      await h.flushMicrotasks();
      check('req2 rendered FreshNet', h.$('telNet').textContent.includes('FreshNet'));
      d1.resolve(makeJsonResponse(200, sampleValidStatus({ telemetry: { ssid: 'StaleNet', ip: '10.0.0.1', rssi: -80 } })));
      await p1;
      await h.flushMicrotasks();
      check('stale req1 did NOT overwrite FreshNet', h.$('telNet').textContent.includes('FreshNet'), h.$('telNet').textContent);
    }

    // 6d. Stale 401 from prior session after logout + re-login MUST NOT kick out new session
    {
      const staleAct = deferred();
      let mode = 'init';
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '111111' },
        fetchHandler: async (call) => {
          if (call.url === '/api/action') return await staleAct.promise;
          return makeJsonResponse(200, sampleValidStatus());
        }
      });
      await h.flushMicrotasks();
      const actP = h.$('nightBtn').click();
      await h.flushMicrotasks();
      await h.$('logoutBtn').click();
      h.$('pinInput').value = '222222';
      await h.$('pinBtn').click();
      await h.flushMicrotasks();
      checkEq('new session B persisted PIN 222222', '222222', h.lsBacking.get('ambient_home_pin_v3'));
      staleAct.resolve(makeJsonResponse(401, { ok: false, error: 'unauthorized' }));
      await actP;
      await h.flushMicrotasks();
      check('stale 401 did NOT kick out session B', !h.$('appWrap').classList.contains('hidden') && h.$('loginCard').classList.contains('hidden'));
      checkEq('stale 401 did NOT wipe session B PIN', '222222', h.lsBacking.get('ambient_home_pin_v3'));
    }

    // 6e. Login PIN-swap race & double-tap withBusy locking
    {
      const loginDef = deferred();
      const actDef = deferred();
      const h = createHarness(html, scriptSrc, {
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return await loginDef.promise;
          return await actDef.promise;
        }
      });
      h.$('pinInput').value = '333333';
      const lp = h.$('pinBtn').click();
      await h.flushMicrotasks();
      checkEq('pinBtn disabled during login (double-tap locked)', true, h.$('pinBtn').disabled);
      await h.$('pinBtn').click(); // ignored while disabled
      checkEq('double-tap pinBtn sent only 1 request', 1, h.fetchCalls.length);
      h.$('pinInput').value = '999999'; // user edits input mid-flight
      loginDef.resolve(makeJsonResponse(200, sampleValidStatus()));
      await lp;
      await h.flushMicrotasks();
      checkEq('login persists verified local v PIN 333333 (not mutated 999999)', '333333', h.lsBacking.get('ambient_home_pin_v3'));

      h.fetchCalls.length = 0;
      h.$('textInput').value = 'hello';
      const tp = h.$('sendTextBtn').click();
      await h.flushMicrotasks();
      checkEq('sendTextBtn disabled while in-flight', true, h.$('sendTextBtn').disabled);
      await h.$('sendTextBtn').click();
      checkEq('double-tap sendTextBtn sent only 1 request', 1, h.fetchCalls.length);
      actDef.resolve(makeJsonResponse(200, { ok: true, message: 'pasted' }));
      await tp;
      await h.flushMicrotasks();
      checkEq('sendTextBtn re-enabled after complete', false, h.$('sendTextBtn').disabled);
    }

    // 6f. AbortError thrown during res.json() body read -> 408 request_timeout (NOT bad_json!)
    {
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
          return {
            ok: true,
            status: 200,
            async json() {
              const e = new Error('Body read aborted');
              e.name = 'AbortError';
              throw e;
            }
          };
        }
      });
      await h.flushMicrotasks();
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      checkEq('AbortError in res.json() yields request_timeout toast', 'Превышено время ожидания ответа ТВ', h.$('toast').textContent);
    }
  }

  // === 7. Exhaustive ERR_MAP/OK_MAP, Non-JSON 503/413/408, confirm=false, Upload Edge Cases, Bridge Flap & WCAG ===
  {
    // 7a. Non-JSON 503/413/408 + complete ERR_MAP codes + bridge_errno_* fallback
    let nextResp = makeJsonResponse(200, sampleValidStatus());
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      confirmResult: false,
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
        return nextResp;
      }
    });
    await h.flushMicrotasks();

    // confirm() === false aborts force-stop cleanly (0 requests)
    h.fetchCalls.length = 0;
    await h.$('appsBox').children[0].children[1].click();
    await h.flushMicrotasks();
    checkEq('confirm()===false sends 0 forcestop requests', 0, h.fetchCalls.length);

    const statusFallbackChecks = [
      [makeRawTextResponse(503, '<html>503 Busy</html>'), 'перегружен'],
      [makeRawTextResponse(408, '<html>408 Timeout</html>'), 'время ожидания'],
      [makeRawTextResponse(413, '<html>413 Too Large</html>'), 'слишком большой'],
      [makeJsonResponse(400, { ok: false, error: 'home_not_active' }), 'главный экран'],
      [makeJsonResponse(400, { ok: false, error: 'invalid_minutes' }), 'таймера сна'],
      [makeJsonResponse(400, { ok: false, error: 'invalid_coordinates' }), 'координаты'],
      [makeJsonResponse(400, { ok: false, error: 'invalid_night_hours' }), 'ночного режима'],
      [makeJsonResponse(400, { ok: false, error: 'bridge_busy' }), 'Root-мост занят'],
      [makeJsonResponse(400, { ok: false, error: 'bridge_permission_denied' }), 'прав доступа'],
      [makeJsonResponse(400, { ok: false, error: 'bridge_errno_13' }), 'Ошибка root-моста (13)'],
      [makeJsonResponse(500, { ok: false, error: 'internal_error' }), 'Внутренняя ошибка']
    ];
    for (const [resp, expectedSub] of statusFallbackChecks) {
      nextResp = resp;
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      check(`error mapping contains '${expectedSub}'`, h.$('toast').textContent.includes(expectedSub), h.$('toast').textContent);
    }

    // OK_MAP action success toasts
    for (const [msg, expectedRu] of [
      ['next_wallpaper', 'Обои переключены'],
      ['ambient_now', 'Заставка запущена'],
      ['sleep_sent', 'Команда HDMI-сна отправлена'],
      ['wake_sent', 'Команда пробуждения отправлена']
    ]) {
      nextResp = makeJsonResponse(200, { ok: true, message: msg });
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      checkEq(`OK_MAP['${msg}']`, expectedRu, h.$('toast').textContent);
    }

    // Upload edge cases: extensionless PNG, extensionless 'png' with JPEG, fake WebP/HTML/GIF/PDF .jpg local reject, arrayBuffer() fail, wpFile reset
    nextResp = makeJsonResponse(200, { ok: true, message: 'saved' });
    const pngMagic = new Uint8Array([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00]).buffer;
    const jpgMagic = new Uint8Array([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10]).buffer;

    h.fetchCalls.length = 0;
    h.$('wpFile').value = 'C:\\fakepath\\wall';
    h.$('wpFile').files = [{ name: 'extensionless_pic', size: 9, async arrayBuffer() { return pngMagic; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    check('extensionless PNG magic -> .png X-Filename', /^web_\d+\.png$/.test(h.fetchCalls[0].headers['X-Filename']), h.fetchCalls[0].headers['X-Filename']);
    checkEq('successful upload resets wpFile.value', '', h.$('wpFile').value);

    h.fetchCalls.length = 0;
    h.$('wpFile').files = [{ name: 'png', size: 6, async arrayBuffer() { return jpgMagic; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    check('extensionless "png" with JPEG magic -> .jpg', /^web_\d+\.jpg$/.test(h.fetchCalls[0].headers['X-Filename']), h.fetchCalls[0].headers['X-Filename']);

    h.fetchCalls.length = 0;
    h.$('wpFile').files = [{ name: 'png', size: 8, async arrayBuffer() { return new Uint8Array(8).buffer; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    check('extensionless "png" without dot defaults to .jpg', /^web_\d+\.jpg$/.test(h.fetchCalls[0].headers['X-Filename']), h.fetchCalls[0].headers['X-Filename']);

    // Local reject fake WebP, HTML, GIF, PDF disguised as .jpg -> 0 fetch calls
    const badFiles = [
      { name: 'fake.jpg', type: 'image/webp', size: 12, async arrayBuffer() { return new Uint8Array(12).buffer; } },
      { name: 'riff.jpg', size: 12, async arrayBuffer() { return new Uint8Array([0x52,0x49,0x46,0x46,0,0,0,0,0x57,0x45,0x42,0x50]).buffer; } },
      { name: 'xss.jpg', size: 12, async arrayBuffer() { return new TextEncoder().encode(' <html>bad').buffer; } },
      { name: 'anim.jpg', size: 6, async arrayBuffer() { return new TextEncoder().encode('GIF89a').buffer; } },
      { name: 'doc.jpg', size: 8, async arrayBuffer() { return new TextEncoder().encode('%PDF-1.4').buffer; } }
    ];
    h.fetchCalls.length = 0;
    for (const bf of badFiles) {
      h.$('wpFile').files = [bf];
      await h.$('wpUploadBtn').click();
      await h.flushMicrotasks();
      checkEq(`bad file '${bf.name}' shows invalid_image_magic`, 'Файл не является корректным JPEG или PNG', h.$('toast').textContent);
    }
    checkEq('all 5 fake image uploads blocked locally (0 fetches)', 0, h.fetchCalls.length);

    // arrayBuffer() rejection recovers button
    h.$('wpFile').files = [{ name: 'broken.jpg', size: 100, async arrayBuffer() { throw new Error('IO fail'); } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    checkEq('arrayBuffer() error shows Russian toast', 'Не удалось прочитать файл', h.$('toast').textContent);
    checkEq('arrayBuffer() error re-enables wpUploadBtn', false, h.$('wpUploadBtn').disabled);
    checkEq('arrayBuffer() error restores wpUploadBtn label', 'Загрузить', h.$('wpUploadBtn').textContent);

    // Dynamic bridge flapping true -> false -> true + wolConfigured + aria-pressed + focused cityIn
    let flapState = sampleValidStatus({ bridgeAvailable: true, nightActive: true, wolConfigured: false });
    const hFlap = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async () => makeJsonResponse(200, flapState)
    });
    await hFlap.flushMicrotasks();
    checkEq('nightActive=true sets aria-pressed=true', 'true', hFlap.$('nightBtn').getAttribute('aria-pressed'));
    checkEq('wolConfigured=false disables wolBtn', true, hFlap.$('wolBtn').disabled);
    checkEq('bridge=true enables dpad OK', false, hFlap.allElements.find(e => e.dataset.key === '23').disabled);

    flapState = sampleValidStatus({ bridgeAvailable: false, nightActive: false, weatherCity: 'Москва' });
    await hFlap.$('refreshBtn').click();
    await hFlap.flushMicrotasks();
    checkEq('flap -> false disables dpad OK', true, hFlap.allElements.find(e => e.dataset.key === '23').disabled);
    checkEq('flap -> false hides kill buttons', 1, hFlap.$('appsBox').children[0].children.length);
    checkEq('flap -> omitted wolConfigured re-enables wolBtn', false, hFlap.$('wolBtn').disabled);
    checkEq('nightActive=false sets aria-pressed=false', 'false', hFlap.$('nightBtn').getAttribute('aria-pressed'));
    checkEq('unfocused cityIn synced to Москва', 'Москва', hFlap.$('cityIn').value);

    flapState = sampleValidStatus({ bridgeAvailable: true, weatherCity: 'Омск' });
    await hFlap.$('refreshBtn').click();
    await hFlap.flushMicrotasks();
    checkEq('flap -> true re-enables dpad OK', false, hFlap.allElements.find(e => e.dataset.key === '23').disabled);
    checkEq('flap -> true restores kill button', 2, hFlap.$('appsBox').children[0].children.length);
    checkEq('cityIn synced to Омск', 'Омск', hFlap.$('cityIn').value);

    // Static mobile / WCAG 2.2 AA / hygiene assertions
    check('viewport includes viewport-fit=cover', /viewport-fit=cover/.test(html));
    check('CSS uses env(safe-area-inset-bottom', /env\(safe-area-inset-bottom/.test(html));
    check('CSS sets 16px on input/select against iOS zoom', /input,select\{[^}]*font-size:16px/.test(html));
    check('CSS enforces 44px min-height on buttons', /button\{[^}]*min-height:44px/.test(html));
    check('CSS uses minmax(0,1fr) on nav4 & grid2', /\.nav4\{[^}]*minmax\(0,1fr\)/.test(html) && /\.grid2\{[^}]*minmax\(0,1fr\)/.test(html));
    check('dead .nav3 rule removed', !/\.nav3\b/.test(html));
    check('#textInput has maxlength="2000"', /id="textInput"[^>]*maxlength="2000"/.test(html));
    check('#nightBtn has aria-pressed', /id="nightBtn"[^>]*aria-pressed=/.test(html));
    check('#toast has aria-atomic="true"', /id="toast"[^>]*aria-atomic="true"/.test(html));
    check('#afrRow and #usbRow have role="group" and aria-label',
      /id="afrRow"[^>]*role="group"[^>]*aria-label=/.test(html) &&
      /id="usbRow"[^>]*role="group"[^>]*aria-label=/.test(html));
  }

  console.log(`web_remote_test.mjs: passed=${passed} failed=${failed}`);
  if (failed > 0) process.exit(1);
}

runAllTests().catch(err => {
  console.error('FATAL in web_remote_test.mjs:', err);
  process.exit(1);
});
