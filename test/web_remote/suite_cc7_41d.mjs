/**
 * Crystal Clean v7 Lane 4_1D_WEB_REMOTE_PWA_HA regression suite (17 web_remote defects + LEGAL-004).
 * Covers: BUG-044..049, CONCURRENCY-027..032, PERF-002, PROTO-006, PROTO-007, UX-006, UX-007.
 * Supports CC7_FILTER=<ID> / --cc7=<ID> for fast per-defect Law-3 TDD & Revert-to-Red.
 */

import {
  createHarness,
  deferred,
  makeBlobResponse,
  makeJsonResponse,
  makeRawTextResponse,
  padBytes,
  sampleValidStatus
} from './web_remote_harness.mjs';

const PNG_MAGIC_BYTES = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];

function makeFakeDateClass(clockObj) {
  return class FakeDate extends Date {
    constructor(...args) {
      if (args.length === 0) super(clockObj.now);
      else super(...args);
    }
    static now() { return clockObj.now; }
  };
}

function createCc7Harness(html, scriptSrc, opts = {}) {
  const clockObj = opts.clock || null;
  let DateCtor = opts.Date || (clockObj ? makeFakeDateClass(clockObj) : Date);
  const preludeParts = [];
  if (opts.performance || opts.BroadcastChannel) {
    const BaseDate = DateCtor;
    DateCtor = class Cc7Date extends BaseDate {};
    if (opts.performance) {
      DateCtor.__cc7Perf = opts.performance;
      preludeParts.push('const performance = Date.__cc7Perf;');
    }
    if (opts.BroadcastChannel) {
      DateCtor.__cc7BC = opts.BroadcastChannel;
      preludeParts.push('const BroadcastChannel = Date.__cc7BC;');
    }
  }
  const src = preludeParts.length ? (preludeParts.join('\n') + '\n' + scriptSrc) : scriptSrc;
  return createHarness(html, src, Object.assign({}, opts, { Date: DateCtor }));
}

function makeAuthHarness(html, scriptSrc, fetchHandler, extra = {}) {
  return createCc7Harness(html, scriptSrc, Object.assign({
    initialSessionStorage: { ambient_home_pin_v3: '739104' },
    fetchHandler
  }, extra));
}

function abortPromise(signal) {
  return new Promise((_, reject) => {
    const onAbort = () => {
      const e = new Error('Aborted');
      e.name = 'AbortError';
      reject(e);
    };
    if (signal && signal.aborted) { onAbort(); return; }
    if (signal) signal.addEventListener('abort', onAbort, { once: true });
  });
}

function makeRealFileBlob(bytes, name = 'backup.json', type = 'application/json') {
  const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  const blob = new Blob([arr], { type });
  Object.defineProperty(blob, 'name', { value: name, configurable: true });
  return blob;
}

function makeBusBroadcastChannel() {
  const channels = new Map();
  return class FakeBroadcastChannel {
    constructor(name) {
      this.name = String(name);
      this.onmessage = null;
      this._listeners = [];
      this._closed = false;
      if (!channels.has(this.name)) channels.set(this.name, new Set());
      channels.get(this.name).add(this);
    }
    addEventListener(ev, fn) {
      if (ev === 'message' && typeof fn === 'function') this._listeners.push(fn);
    }
    removeEventListener(ev, fn) {
      const i = this._listeners.indexOf(fn);
      if (i >= 0) this._listeners.splice(i, 1);
    }
    postMessage(data) {
      if (this._closed) return;
      const peers = channels.get(this.name) || new Set();
      for (const peer of peers) {
        if (peer === this || peer._closed) continue;
        const ev = { data };
        if (typeof peer.onmessage === 'function') peer.onmessage(ev);
        for (const fn of peer._listeners.slice()) fn(ev);
      }
    }
    close() {
      this._closed = true;
      const peers = channels.get(this.name);
      if (peers) peers.delete(this);
    }
  };
}

function extractCss(html) {
  const m = /<style\b[^>]*>([\s\S]*?)<\/style>/i.exec(html);
  return m ? m[1] : '';
}

export const CC7_41D_CASES = {
  async 'BUG-044'({ html, scriptSrc, check, checkEq }) {
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
      return makeJsonResponse(200, { ok: true, changed: true, message: 'backup_restored' });
    });
    await h.flushMicrotasks();
    h.fetchCalls.length = 0;

    // 1. CP1251 non-UTF-8 file (real Blob having both .text() and .arrayBuffer()) MUST fail locally with invalid_backup (0 U+FFFD modal/POST)
    const enc = new TextEncoder();
    const prefix = enc.encode('{"schemaVersion":3,"wol":{"name":"');
    const cp1251Word = new Uint8Array([0xD2, 0xE5, 0xF1, 0xF2]); // "Тест" in CP1251 (invalid UTF-8)
    const suffix = enc.encode('"}}');
    const cp1251Bytes = new Uint8Array(prefix.length + cp1251Word.length + suffix.length);
    cp1251Bytes.set(prefix, 0);
    cp1251Bytes.set(cp1251Word, prefix.length);
    cp1251Bytes.set(suffix, prefix.length + cp1251Word.length);
    h.$('backupFile').files = [makeRealFileBlob(cp1251Bytes, 'cp1251.json')];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();
    check('[BUG-044] CP1251 backup does NOT open confirm modal', h.$('modalBg').classList.contains('hidden'));
    checkEq('[BUG-044] CP1251 backup sends 0 fetches', 0, h.fetchCalls.length);
    check('[BUG-044] CP1251 backup shows invalid_backup error (not size error)',
      h.$('toast').textContent.includes('Некорректный JSON-файл резервной копии') && !h.$('toast').textContent.includes('256 КБ'),
      h.$('toast').textContent);

    // 2. 120 KB binary garbage (<256 KB raw, but >360 KB if decoded with U+FFFD via File.text()) MUST fail with invalid_backup, NOT >256 KB
    const bin120k = new Uint8Array(120 * 1024);
    bin120k.fill(0xFF);
    h.$('backupFile').files = [makeRealFileBlob(bin120k, 'bin120k.json')];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();
    check('[BUG-044] 120 KB binary fails locally with invalid_backup (no misleading 256 KB error)',
      h.$('toast').textContent.includes('Некорректный JSON-файл резервной копии') && !h.$('toast').textContent.includes('256 КБ'),
      h.$('toast').textContent);
    checkEq('[BUG-044] 120 KB binary sends 0 fetches', 0, h.fetchCalls.length);

    // 3. Valid UTF-8 WITH BOM accepted cleanly and posted without leading BOM
    const validObjStr = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } });
    const utf8Body = enc.encode(validObjStr);
    const bomBytes = new Uint8Array(3 + utf8Body.length);
    bomBytes.set([0xEF, 0xBB, 0xBF], 0);
    bomBytes.set(utf8Body, 3);
    h.$('backupFile').files = [makeRealFileBlob(bomBytes, 'bom.json')];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();
    check('[BUG-044] valid UTF-8 BOM backup opens confirm modal', !h.$('modalBg').classList.contains('hidden'));
    const okBtn = h.createdElements.filter(e => e.id === 'backupConfirmBtn').pop();
    await okBtn.click();
    await h.flushMicrotasks();
    const bomImpCall = h.fetchCalls.find(c => c.url === '/api/backup');
    checkEq('[BUG-044] BOM backup POSTed cleanly without leading U+FEFF', validObjStr, bomImpCall && bomImpCall.body);

    // 4. Oversized 262145-byte UTF-8 file rejected with 256 KB message BEFORE decoding
    h.fetchCalls.length = 0;
    const overBytes = new Uint8Array(262145);
    overBytes.fill(0x20);
    h.$('backupFile').files = [makeRealFileBlob(overBytes, 'over.json')];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();
    check('[BUG-044] >256 KiB raw byteLength rejected with 256 КБ error', h.$('toast').textContent.includes('256 КБ'), h.$('toast').textContent);
    checkEq('[BUG-044] >256 KiB sends 0 fetches', 0, h.fetchCalls.length);
  },

  async 'BUG-045'({ html, scriptSrc, check, checkEq }) {
    let actDef = null;
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      if (c.url === '/api/action' && actDef) {
        const d = actDef; actDef = null;
        return await d.promise;
      }
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();

    // 1. Focus #nightBtn, activate with Space -> in-flight disabled causes browser focus drop to BODY -> 2nd Space MUST be a no-op (0 media_play_pause)
    const nightBtn = h.$('nightBtn');
    nightBtn.focus();
    h.fetchCalls.length = 0;
    actDef = deferred();
    const dNight = actDef;
    h.document.dispatchEvent({ type: 'keydown', key: ' ', code: 'Space', preventDefault() {} });
    const pNight = nightBtn.click();
    await h.flushMicrotasks();
    h.document.activeElement = h.document.body; // Simulate native browser blur when button becomes disabled
    let preventedSpace = false;
    h.document.dispatchEvent({ type: 'keydown', key: ' ', code: 'Space', preventDefault() { preventedSpace = true; } });
    await h.flushMicrotasks();
    const actionsDuringNight = h.fetchCalls.filter(c => c.url === '/api/action').map(c => JSON.parse(c.body).action);
    checkEq('[BUG-045] double-Space on busy #nightBtn fires ONLY night_toggle (0 phantom media_play_pause)',
      JSON.stringify(['night_toggle']), JSON.stringify(actionsDuringNight));
    check('[BUG-045] second Space while #nightBtn busy calls preventDefault', preventedSpace);
    dNight.resolve(makeJsonResponse(200, { ok: true, result: 'night_updated' }));
    await pNight;
    await h.flushMicrotasks();
    checkEq('[BUG-045] focus restored to #nightBtn after settle', nightBtn, h.document.activeElement);

    // 2. Focus #muteBtn, activate with Enter -> browser drops focus to BODY -> 2nd Enter MUST be a no-op (0 KEYCODE_DPAD_CENTER)
    const muteBtn = h.$('muteBtn');
    muteBtn.focus();
    h.fetchCalls.length = 0;
    actDef = deferred();
    const dMute = actDef;
    h.document.dispatchEvent({ type: 'keydown', key: 'Enter', code: 'Enter', preventDefault() {} });
    const pMute = muteBtn.click();
    await h.flushMicrotasks();
    h.document.activeElement = h.document.body;
    h.document.dispatchEvent({ type: 'keydown', key: 'Enter', code: 'Enter', preventDefault() {} });
    await h.flushMicrotasks();
    const keysDuringMute = h.fetchCalls.filter(c => c.url === '/api/key');
    checkEq('[BUG-045] double-Enter on busy #muteBtn sends 0 phantom /api/key (DPAD_CENTER)', 0, keysDuringMute.length);
    checkEq('[BUG-045] double-Enter on busy #muteBtn sends ONLY 1 /api/action (volume_mute)', 1, h.fetchCalls.length);
    dMute.resolve(makeJsonResponse(200, { ok: true, result: 'volume_muted' }));
    await pMute;
    await h.flushMicrotasks();

    // 3. Normal Space & Enter on document.body (no busy button) still work as PC shortcuts
    h.document.activeElement = h.document.body;
    h.fetchCalls.length = 0;
    h.document.dispatchEvent({ type: 'keydown', key: ' ', code: 'Space', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[BUG-045] idle Space on BODY still fires media_play_pause',
      '{"action":"media_play_pause"}', h.fetchCalls[0] && h.fetchCalls[0].body);
  },

  async 'BUG-046'({ html, scriptSrc, check, checkEq }) {
    let statusObj = sampleValidStatus({
      telemetry: {
        ssid: { toString: null, valueOf: null },
        ip: [1, 2],
        rssi: -55,
        socTempC: -5,
        memAvailMb: 8192,
        memTotalMb: 2048,
        storageAvailMb: 100000,
        storageTotalMb: 16384
      },
      sleepActive: true,
      sleepRemainingSec: 999999999,
      displayModes: [
        { w: 1920, h: 1080, fps: Object.create(null) },
        { w: 1920, h: 1080, fps: { toString: null, valueOf: null } },
        { w: 1920, h: 1080, fps: 24 },
        { w: 1920, h: 1080, fps: 60 }
      ]
    });
    let liteObj = { ok: true, socTempC: null };
    let backupResp = {
      ok: true,
      changed: true,
      warnings: ['warn_alpha', { toString: null, valueOf: null }, 42, null, 'warn_beta']
    };
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, statusObj);
      if (c.url === '/api/status?scope=lite') return makeJsonResponse(200, liteObj);
      if (c.url === '/api/backup' && c.method === 'POST') return makeJsonResponse(200, backupResp);
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();

    // 1. No [object Object] or array coercion in #telNet, no TypeError on null-proto fps
    const telNetTxt = h.$('telNet').textContent;
    check('[BUG-046] #telNet rejects object ssid & array ip (0 [object Object], 0 "1,2")',
      !telNetTxt.includes('[object Object]') && !telNetTxt.includes('1,2') && telNetTxt.includes('LAN'), telNetTxt);

    // 2. Domain clamps: socTempC in [1,125], RAM avail<=total, Disk avail<=total, sleepRemainingSec <= 14400
    const telHwTxt = h.$('telHw').textContent;
    check('[BUG-046] out-of-range socTempC=-5 omitted from #telHw', !telHwTxt.includes('SoC'), telHwTxt);
    check('[BUG-046] RAM avail clamped <= total (2.00/2.00 ГБ)', telHwTxt.includes('RAM 2.00/2.00 ГБ'), telHwTxt);
    check('[BUG-046] Disk avail clamped <= total (16.0/16.0 ГБ)', telHwTxt.includes('Диск 16.0/16.0 ГБ'), telHwTxt);
    const cdTxt = h.$('sleepCountdown').textContent;
    check('[BUG-046] sleepRemainingSec clamped to <= 14400s (240:00)', cdTxt.includes('240:00'), cdTxt);
    checkEq('[BUG-046] AFR rendered valid modes despite null-proto object fps', 3, h.$('afrRow').children.length);

    // 3. Explicit null clears stale socTempC (both root socTempC:null and telemetry.socTempC:null) + __proto__ safety
    const protoTel = JSON.parse('{"__proto__":{"cc7Polluted":true},"ssid":"CleanNet","socTempC":78.5,"memAvailMb":1024,"memTotalMb":2048}');
    statusObj = sampleValidStatus({ telemetry: protoTel });
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    check('[BUG-046] valid socTempC=78.5 rendered', h.$('telHw').textContent.includes('SoC 78.5°C'), h.$('telHw').textContent);
    checkEq('[BUG-046] __proto__ telemetry key never pollutes Object.prototype', undefined, ({}).cc7Polluted);

    liteObj = { ok: true, socTempC: null };
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[BUG-046] explicit root socTempC:null clears stale temperature pill',
      !h.$('telHw').textContent.includes('SoC'), h.$('telHw').textContent);

    // Repeat with telemetry: { socTempC: null }
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    check('[BUG-046] restored socTempC=78.5 before telemetry.socTempC:null test', h.$('telHw').textContent.includes('SoC 78.5°C'));
    liteObj = { ok: true, telemetry: JSON.parse('{"__proto__":{"cc7Polluted2":true},"socTempC":null}') };
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[BUG-046] explicit telemetry.socTempC:null clears stale temperature pill',
      !h.$('telHw').textContent.includes('SoC'), h.$('telHw').textContent);
    checkEq('[BUG-046] lite __proto__ telemetry key never pollutes Object.prototype', undefined, ({}).cc7Polluted2);

    // 4. Backup warnings[] with {toString: null, valueOf: null} does NOT throw uncaught TypeError
    const validBk = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } });
    h.$('backupFile').files = [makeRealFileBlob(new TextEncoder().encode(validBk), 'ok.json')];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();
    let threw = false;
    try {
      await h.createdElements.filter(e => e.id === 'backupConfirmBtn').pop().click();
      await h.flushMicrotasks();
    } catch (_) {
      threw = true;
    }
    checkEq('[BUG-046] hostile backup warnings[] throws 0 TypeErrors', false, threw);
    check('[BUG-046] backup warnings[] renders only string entries cleanly',
      h.$('toast').textContent.includes('warn_alpha; warn_beta') && !h.$('toast').textContent.includes('[object Object]'),
      h.$('toast').textContent);
  },

  async 'BUG-047'({ html, scriptSrc, check, checkEq }) {
    // Part A: 20x '+' at vol=14 (volMax=15) then 3x '-' -> settles at 12 with 0 phantom positive POSTs
    let tvVol = 14;
    let inFlight = 0, peakInFlight = 0;
    const sentVolReqs = [];
    const pendingDefs = [];
    let deferMode = true;

    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ volume: { level: tvVol, max: 15, muted: false } }));
      if (c.url === '/api/action') {
        const b = JSON.parse(c.body);
        if (b.action === 'volume_step' || b.action === 'volume_set') {
          inFlight++;
          peakInFlight = Math.max(peakInFlight, inFlight);
          sentVolReqs.push(b);
          if (deferMode) {
            const d = deferred();
            pendingDefs.push({ d, b });
            await d.promise;
          }
          if (b.action === 'volume_step') tvVol = Math.max(0, Math.min(15, tvVol + b.delta));
          if (b.action === 'volume_set') tvVol = Math.max(0, Math.min(15, b.level));
          inFlight--;
          return makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: tvVol, max: 15, muted: false } } });
        }
      }
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();

    const drainAllDefs = async () => {
      let guard = 0;
      while (pendingDefs.length > 0 && guard++ < 40) {
        const item = pendingDefs.shift();
        item.d.resolve();
        await h.flushMicrotasks();
      }
    };

    for (let i = 0; i < 20; i++) h.$('volUpBtn').click();
    for (let i = 0; i < 3; i++) h.$('volDownBtn').click();
    await h.flushMicrotasks();
    await drainAllDefs();

    const posSteps = sentVolReqs.filter(r => r.action === 'volume_step' && r.delta > 0);
    checkEq('[BUG-047] 20x + at 14/15 sends ONLY 1 positive step (0 phantom positive POSTs)', 1, posSteps.length);
    checkEq('[BUG-047] 20x + then 3x - settles TV volume at 12 (volMax-3)', 12, tvVol);
    checkEq('[BUG-047] 20x + then 3x - settles UI at 12/15', '12/15', h.$('volVal').textContent);
    checkEq('[BUG-047] peak concurrent volume requests strictly 1', 1, peakInFlight);

    // Part B: 20x '-' at floor 0 then 3x '+' -> settles at 3 with 0 phantom negative POSTs
    deferMode = false;
    sentVolReqs.length = 0;
    h.$('volSlider').value = '0';
    h.$('volSlider').dispatchEvent({ type: 'change', target: h.$('volSlider') });
    await h.flushMicrotasks();
    checkEq('[BUG-047] moved TV volume to floor 0', 0, tvVol);

    deferMode = true;
    sentVolReqs.length = 0;
    for (let i = 0; i < 20; i++) h.$('volDownBtn').click();
    for (let i = 0; i < 3; i++) h.$('volUpBtn').click();
    await h.flushMicrotasks();
    await drainAllDefs();
    const negStepsAtZero = sentVolReqs.filter(r => r.action === 'volume_step' && r.delta < 0);
    checkEq('[BUG-047] 20x - at floor 0 sends 0 negative POSTs', 0, negStepsAtZero.length);
    checkEq('[BUG-047] 20x - at 0 then 3x + settles TV volume at 3', 3, tvVol);
    checkEq('[BUG-047] 20x - at 0 then 3x + settles UI at 3/15', '3/15', h.$('volVal').textContent);

    // Part C: Debounced slider drag 5 -> 12 followed immediately by '+' never loses the drag (settles at 13!)
    deferMode = false;
    h.$('volSlider').value = '5';
    h.$('volSlider').dispatchEvent({ type: 'change', target: h.$('volSlider') });
    await h.flushMicrotasks();
    sentVolReqs.length = 0;
    h.$('volSlider').value = '12';
    h.$('volSlider').dispatchEvent({ type: 'input', target: h.$('volSlider') }); // 180ms debounce armed
    await h.$('volUpBtn').click();
    await h.flushMicrotasks();
    checkEq('[BUG-047] debounced slider drag 5->12 + step +1 settles TV at 13 (drag preserved)', 13, tvVol);
    checkEq('[BUG-047] debounced slider drag + step UI at 13/15', '13/15', h.$('volVal').textContent);

    // Part D: Concurrent volume_set(10) + volume_step(+1) strictly serialized (peakInFlight === 1, settles at 11)
    deferMode = true;
    peakInFlight = 0;
    sentVolReqs.length = 0;
    h.$('volSlider').value = '10';
    h.$('volSlider').dispatchEvent({ type: 'change', target: h.$('volSlider') });
    await h.flushMicrotasks();
    h.$('volUpBtn').click();
    await h.flushMicrotasks();
    checkEq('[BUG-047] volume_set(10) + volume_step(+1) serialized (peakInFlight === 1)', 1, peakInFlight);
    await drainAllDefs();
    checkEq('[BUG-047] serialized volume_set(10) + step(+1) settles TV at 11', 11, tvVol);
    checkEq('[BUG-047] serialized volume_set(10) + step(+1) settles UI at 11/15', '11/15', h.$('volVal').textContent);

    // Part E: Fixed-volume (0/15) & BT safe-volume cap (8/15) terminate after 1 POST, clear volQueueBusy, sync UI
    for (const [label, fixedLvl, taps] of [['fixed-volume 0/15', 0, 6], ['BT safe-volume cap 8/15', 8, 7]]) {
      let stepPosts = 0;
      const hCap = makeAuthHarness(html, scriptSrc, async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ volume: { level: fixedLvl, max: 15, muted: false } }));
        if (c.url === '/api/action' && JSON.parse(c.body).action === 'volume_step') {
          if (++stepPosts > 15) return makeJsonResponse(500, { ok: false, error: 'loop_guard' });
          return makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: fixedLvl, max: 15, muted: false } } });
        }
        return makeJsonResponse(200, { ok: true });
      });
      await hCap.flushMicrotasks();
      for (let i = 0; i < taps; i++) hCap.$('volUpBtn').click();
      await hCap.flushMicrotasks();
      checkEq(`[BUG-047] ${label} terminates after 1 volume_step POST`, 1, stepPosts);
      checkEq(`[BUG-047] ${label} clears volQueueBusy (no is-pending)`, false, hCap.$('volVal').classList.contains('is-pending'));
      checkEq(`[BUG-047] ${label} syncs UI & slider to ${fixedLvl}/15`, `${fixedLvl}/15:${fixedLvl}`, `${hCap.$('volVal').textContent}:${hCap.$('volSlider').value}`);
    }

    // Part F: Superseded volume_step r.ok updates lastConfirmedVol before superseding volume_set 500
    const stepDef = deferred(), setDef = deferred();
    const hSup = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ volume: { level: 5, max: 15, muted: false } }));
      if (c.url === '/api/action') {
        const act = JSON.parse(c.body).action;
        if (act === 'volume_step') return await stepDef.promise;
        if (act === 'volume_set') return await setDef.promise;
      }
      return makeJsonResponse(200, { ok: true });
    });
    await hSup.flushMicrotasks();
    hSup.$('volUpBtn').click();
    await hSup.flushMicrotasks();
    hSup.$('volSlider').value = '12'; hSup.$('volSlider').dispatchEvent({ type: 'change', target: hSup.$('volSlider') });
    await hSup.flushMicrotasks();
    stepDef.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 6, max: 15, muted: false } } }));
    await hSup.flushMicrotasks();
    setDef.resolve(makeJsonResponse(500, { ok: false, error: 'internal_error' }));
    await hSup.flushMicrotasks();
    checkEq('[BUG-047] superseded volume_step updates lastConfirmedVol (failed volume_set rolls back to 6/15)', '6/15', hSup.$('volVal').textContent);
  },

  async 'BUG-048'({ html, scriptSrc, check, checkEq }) {
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ weatherCity: 'Казань', weatherSummary: '+4° · Ясно' }));
      return makeJsonResponse(200, { ok: true, result: 'config_saved' });
    });
    await h.flushMicrotasks();
    h.fetchCalls.length = 0;

    // Single 66-unit grapheme cluster ('a' + 65 combining acute accents) -> truncateSurrogateSafe(..., 64) yields ''
    h.$('cityIn').value = 'a' + '\u0301'.repeat(65);
    await h.$('saveCityBtn').click();
    await h.flushMicrotasks();
    checkEq('[BUG-048] oversized single-grapheme city sends 0 /api/config requests (never wipes weather)', 0, h.fetchCalls.length);
    check('[BUG-048] oversized single-grapheme city shows ERR_MAP.invalid_city toast',
      h.$('toast').textContent.includes('Некорректное название города') && h.$('toast').classList.contains('is-err'),
      h.$('toast').textContent);
    check('[BUG-048] existing saved weather city preserved in #telMeta', h.$('telMeta').textContent.includes('Казань'), h.$('telMeta').textContent);

    // Explicit empty string still allowed to disable weather
    h.$('cityIn').value = '';
    await h.$('saveCityBtn').click();
    await h.flushMicrotasks();
    checkEq('[BUG-048] explicit empty city still sends {weatherCity:""}',
      JSON.stringify({ weatherCity: '' }), h.fetchCalls[0] && h.fetchCalls[0].body);
  },

  async 'BUG-049'({ html, scriptSrc, check, checkEq }) {
    const wallClock = { now: new Date(2026, 5, 1, 12, 0, 0, 0).getTime() };
    let monoMs = 10000;
    const perf = { now: () => monoMs };

    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        wallClock.now += 3600000; // +60m NTP forward jump mid-request!
        monoMs += 35;             // Actual monotonic RTT = 35ms
        return makeJsonResponse(200, sampleValidStatus({
          bridgeAvailable: true,
          sleepActive: true,
          sleepRemainingSec: 3600,
          sleepBadge: '60м'
        }));
      }
      return makeJsonResponse(200, { ok: true, result: 'sleep_sent' });
    }, { clock: wallClock, performance: perf });
    await h.flushMicrotasks();

    // 1. RTT uses monotonic clock (35ms, NOT 3600035ms!)
    check('[BUG-049] #telFresh RTT uses monotonic clock (35 мс despite +60m wall-clock jump)',
      h.$('telFresh').textContent.includes('· 35 мс'), h.$('telFresh').textContent);

    // 2. Sleep countdown survives +61m forward wall-clock jump (must NOT prematurely clear to OFF!)
    wallClock.now += 61 * 60 * 1000;
    monoMs += 1000;
    h.timers.fireAll(t => t.ms === 1000);
    check('[BUG-049] +61m wall-clock jump does NOT prematurely hide sleep countdown',
      !h.$('sleepCountdown').classList.contains('hidden') && h.$('sleepCountdown').textContent.includes('59:59'),
      h.$('sleepCountdown').textContent);

    // 3. Sleep countdown survives -60m backward wall-clock jump (must NOT inflate to 119m!)
    wallClock.now -= 60 * 60 * 1000;
    monoMs += 1000;
    h.timers.fireAll(t => t.ms === 1000);
    check('[BUG-049] -60m wall-clock jump does NOT inflate sleep countdown',
      h.$('sleepCountdown').textContent.includes('59:58'), h.$('sleepCountdown').textContent);

    // 4. Hold-repeat suppressClickUntil survives -60m backward wall-clock jump (no 1-hour click freeze!)
    const upBtn = h.allElements.find(e => e.dataset.key === '19');
    upBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
    h.timers.fireAll(t => t.ms === 420);
    await h.flushMicrotasks();
    upBtn.dispatchEvent({ type: 'pointerup', button: 0 });
    wallClock.now -= 60 * 60 * 1000;
    monoMs += 500; // Past 400ms suppression window monotonically
    let blocked = false;
    upBtn.dispatchEvent({ type: 'click', detail: 1, preventDefault() { blocked = true; }, stopImmediatePropagation() { blocked = true; } });
    checkEq('[BUG-049] -60m wall-clock jump does NOT freeze button click after 500ms monotonic elapsed', false, blocked);

    // 5. Action toast pause/resume deadline uses monotonic clock (no 1-hour stuck toast on -60m jump!)
    await h.$('hdmiSleepBtn').click();
    await h.createdElements.filter(e => e.id === 'confirmOkBtn').pop().click();
    await h.flushMicrotasks();
    wallClock.now -= 60 * 60 * 1000;
    monoMs += 100;
    h.$('toast').dispatchEvent({ type: 'pointerenter' });
    h.$('toast').dispatchEvent({ type: 'pointerleave' });
    const toastTimers = h.timers.list().filter(t => t.ms > 1000 && t.ms !== 25000);
    check('[BUG-049] toast resume delay stays <= 20000ms despite -60m wall-clock jump',
      toastTimers.length > 0 && toastTimers.every(t => t.ms <= 20000), JSON.stringify(toastTimers.map(t => t.ms)));
  },

  async 'CONCURRENCY-027'({ html, scriptSrc, check, checkEq }) {
    let impDef = null, rbDef = null;
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ backupUndoAvailable: true }));
      if (c.url === '/api/backup' && c.method === 'POST' && impDef) return await impDef.promise;
      if (c.url === '/api/backup/rollback' && rbDef) return await rbDef.promise;
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();
    check('[CONCURRENCY-027] #backupUndoRow visible initially', !h.$('backupUndoRow').classList.contains('hidden'));

    // 1. Start in-flight POST /api/backup -> #importBtn, #rollbackBackupBtn, AND #exportBtn ALL locked
    const validBk = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } });
    h.$('backupFile').files = [makeRealFileBlob(new TextEncoder().encode(validBk), 'bk.json')];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();
    impDef = deferred();
    h.fetchCalls.length = 0;
    const pImp = h.createdElements.filter(e => e.id === 'backupConfirmBtn').pop().click();
    await h.flushMicrotasks();
    check('[CONCURRENCY-027] import locks #importBtn, #rollbackBackupBtn, and #exportBtn together',
      h.$('importBtn').disabled && h.$('rollbackBackupBtn').disabled && h.$('exportBtn').disabled);
    const pRbBlocked = h.$('rollbackBackupBtn').click();
    const pExpBlocked = h.$('exportBtn').click();
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-027] Rollback and Export blocked while POST /api/backup in-flight (only 1 fetch)', 1, h.fetchCalls.length);
    impDef.resolve(makeJsonResponse(200, { ok: true, changed: true, message: 'backup_restored' }));
    await Promise.all([pImp, pRbBlocked, pExpBlocked]);
    await h.flushMicrotasks();
    check('[CONCURRENCY-027] all 3 backup buttons unlocked after import completes',
      !h.$('importBtn').disabled && !h.$('rollbackBackupBtn').disabled && !h.$('exportBtn').disabled);

    // 2. Start in-flight POST /api/backup/rollback -> all 3 locked until rollback completes
    rbDef = deferred();
    h.fetchCalls.length = 0;
    await h.$('rollbackBackupBtn').click();
    const pRb = h.createdElements.filter(e => e.id === 'rollbackConfirmBtn').pop().click();
    await h.flushMicrotasks();
    check('[CONCURRENCY-027] rollback locks #importBtn, #rollbackBackupBtn, and #exportBtn together',
      h.$('importBtn').disabled && h.$('rollbackBackupBtn').disabled && h.$('exportBtn').disabled);
    const pExpBlocked2 = h.$('exportBtn').click();
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-027] Export blocked while POST /api/backup/rollback in-flight', 1, h.fetchCalls.length);
    rbDef.resolve(makeJsonResponse(200, { ok: true, message: 'backup_rolled_back' }));
    await Promise.all([pRb, pExpBlocked2]);
    await h.flushMicrotasks();
    check('[CONCURRENCY-027] all 3 backup buttons unlocked after rollback completes',
      !h.$('importBtn').disabled && !h.$('rollbackBackupBtn').disabled && !h.$('exportBtn').disabled);
  },

  async 'CONCURRENCY-028'({ html, scriptSrc, check, checkEq }) {
    const defs = {};
    let nightPeak = 0, nightIn = 0, sleepPeak = 0, sleepIn = 0, dockPeak = 0, dockIn = 0;
    let wpSrcCalls = 0, clipDef = null;
    let statusSignal = null, deferStatus = false;

    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        if (deferStatus) {
          statusSignal = c.signal;
          return await abortPromise(c.signal);
        }
        return makeJsonResponse(200, sampleValidStatus({
          bridgeAvailable: true,
          wallpaperSource: 'ALL',
          weatherCity: 'Казань',
          sleepActive: false
        }));
      }
      if (c.url === '/api/action') {
        const b = JSON.parse(c.body);
        if (b.action.startsWith('night_')) {
          nightIn++; nightPeak = Math.max(nightPeak, nightIn);
          if (defs.night) await defs.night.promise;
          nightIn--;
          return makeJsonResponse(200, { ok: true, state: { nightActive: b.action === 'night_on', nightMode: b.action === 'night_on' ? 'ON' : 'OFF' } });
        }
        if (b.action === 'sleep_timer') {
          sleepIn++; sleepPeak = Math.max(sleepPeak, sleepIn);
          if (defs.sleep) await defs.sleep.promise;
          sleepIn--;
          return makeJsonResponse(200, { ok: true, state: { sleepActive: b.minutes > 0, sleepRemainingSec: b.minutes * 60 } });
        }
      }
      if (c.url === '/api/config') {
        const b = JSON.parse(c.body);
        if ('wallpaperSource' in b) {
          wpSrcCalls++;
          if (wpSrcCalls === 1) return await defs.wp1.promise;
          return makeJsonResponse(500, { ok: false, error: 'internal_error' });
        }
        if ('weatherCity' in b && defs.cityUndo) return await defs.cityUndo.promise;
        return makeJsonResponse(200, { ok: true, result: 'config_saved' });
      }
      if (c.url === '/api/dock') {
        dockIn++; dockPeak = Math.max(dockPeak, dockIn);
        if (defs.dock) await defs.dock.promise;
        dockIn--;
        return makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' });
      }
      return makeJsonResponse(200, { ok: true });
    }, {
      clipboard: {
        writeText() {
          clipDef = deferred();
          return clipDef.promise;
        }
      }
    });
    await h.flushMicrotasks();

    // 1. Night Mode sibling group lock: nightOnBtn locks nightOffBtn/nightAutoBtn/nightBtn
    defs.night = deferred();
    const pNight = h.$('nightOnBtn').click();
    await h.flushMicrotasks();
    check('[CONCURRENCY-028] Night ON locks sibling #nightOffBtn/#nightAutoBtn/#nightBtn',
      h.$('nightOffBtn').disabled && h.$('nightAutoBtn').disabled && h.$('nightBtn').disabled);
    const pNight2 = h.$('nightOffBtn').click();
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] Night sibling peak concurrency === 1', 1, nightPeak);
    defs.night.resolve();
    await Promise.all([pNight, pNight2]);
    await h.flushMicrotasks();
    check('[CONCURRENCY-028] Night buttons unlocked & ON matches TV', !h.$('nightOffBtn').disabled && h.$('nightOnBtn').classList.contains('active'));

    // 2. Sleep Timer sibling group lock: chip 30m locks chip 60m, #sleepBtn, #sleepSel
    const chip30 = h.allElements.find(e => e.dataset && e.dataset.sleep === '30');
    const chip60 = h.allElements.find(e => e.dataset && e.dataset.sleep === '60');
    defs.sleep = deferred();
    const pSleep = chip30.click();
    await h.flushMicrotasks();
    check('[CONCURRENCY-028] Sleep 30m chip locks sibling 60m chip, #sleepBtn, and #sleepSel',
      chip60.disabled && h.$('sleepBtn').disabled && h.$('sleepSel').disabled);
    const pSleep2 = chip60.click();
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] Sleep sibling peak concurrency === 1', 1, sleepPeak);
    defs.sleep.resolve();
    await Promise.all([pSleep, pSleep2]);
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] Sleep UI settled at 30m', '30', h.$('sleepSel').value);

    // 3. Overlapping Settings select failure reconciles baseline (CUSTOM slow 200 OK + BUILTIN fast 500 -> UI=CUSTOM + refresh armed!)
    defs.wp1 = deferred();
    h.$('wpSourceSel').value = 'CUSTOM';
    h.$('wpSourceSel').dispatchEvent({ type: 'change', target: h.$('wpSourceSel') });
    h.$('wpSourceSel').value = 'BUILTIN';
    h.$('wpSourceSel').dispatchEvent({ type: 'change', target: h.$('wpSourceSel') });
    await h.flushMicrotasks(); // BUILTIN failed 500 while CUSTOM still in-flight
    defs.wp1.resolve(makeJsonResponse(200, { ok: true, result: 'config_saved' }));
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] overlapping wpSourceSel advances saved baseline to CUSTOM (not stale ALL)', 'CUSTOM', h.$('wpSourceSel').value);
    check('[CONCURRENCY-028] overlapping wpSourceSel failure schedules status refresh reconciliation',
      h.timers.list().some(t => t.ms >= 200 && t.ms <= 600));

    // 4. Toast Undo guards #saveCityBtn with busy lock
    h.$('cityIn').value = '';
    await h.$('saveCityBtn').click();
    await h.flushMicrotasks();
    const undoBtn = Array.from(h.$('toast').children).find(c => c.tagName === 'BUTTON');
    check('[CONCURRENCY-028] city clear produced Undo toast button', !!undoBtn);
    defs.cityUndo = deferred();
    const pUndo = undoBtn ? undoBtn.click() : Promise.resolve();
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] city Undo engages busy lock on #saveCityBtn', true, h.$('saveCityBtn').disabled);
    defs.cityUndo.resolve(makeJsonResponse(200, { ok: true, result: 'config_saved' }));
    await pUndo;
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] #saveCityBtn unlocked after city Undo completes', false, h.$('saveCityBtn').disabled);

    // 5. Dock cross-row concurrency blocked
    await h.$('toggleDockEdit').click();
    const dRows = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
    defs.dock = deferred();
    const pDock1 = dRows[0].children[1].click();
    await h.flushMicrotasks();
    const pDock2 = dRows[1].children[4].click();
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] concurrent Dock cross-row click serialized/blocked (peak === 1)', 1, dockPeak);
    defs.dock.resolve();
    await Promise.all([pDock1, pDock2]);
    await h.flushMicrotasks();

    // 6. Tab hide aborts in-flight background loadStatus(false)
    deferStatus = true;
    h.$('refreshBtn').click();
    await h.flushMicrotasks();
    h.document.visibilityState = 'hidden';
    h.document.dispatchEvent({ type: 'visibilitychange' });
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] visibilitychange hidden aborts in-flight status refresh', true, !!(statusSignal && statusSignal.aborted));
    check('[CONCURRENCY-028] aborted refresh on tab hide does NOT show #offlineBanner', h.$('offlineBanner').classList.contains('hidden'));
    h.document.visibilityState = 'visible';
    deferStatus = false;

    // 7. Post-logout copyTextSafe await leaks 0 toasts and 0 timers
    const copyBtn = h.allElements.find(e => e.dataset && e.dataset.snip === 'curl');
    const pCopy = copyBtn.click();
    await h.flushMicrotasks();
    await h.$('logoutBtn').click();
    await h.flushMicrotasks();
    const timersAfterLogout = h.timers.count();
    clipDef.resolve();
    await pCopy;
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] post-logout copyTextSafe leaks 0 toast on login screen', 'none', h.$('toast').style.display);
    checkEq('[CONCURRENCY-028] post-logout copyTextSafe leaks 0 snipTimers', timersAfterLogout, h.timers.count());

    // 8. Out-of-order overlapping Settings r.ok (req1 slow 200 after req2 fast 200) keeps newer lastSaved* & schedules refresh
    for (const [id, key, prop, v1, v2, v3] of [
      ['clockStyleSel', 'clockStyle', 'value', 'CINEMA', 'MINIMAL', 'BOLD'],
      ['sleepHdmiOff', 'sleepHdmiOff', 'checked', false, true, false],
      ['wpSourceSel', 'wallpaperSource', 'value', 'CUSTOM', 'BUILTIN', 'ALL'],
      ['wpLockChk', 'wallpaperLocked', 'checked', true, false, true]
    ]) {
      let n = 0; const slowDef = deferred();
      const hs = makeAuthHarness(html, scriptSrc, async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true, clockStyle: 'THIN', sleepHdmiOff: true, wallpaperSource: 'ALL', wallpaperLocked: false }));
        if (c.url === '/api/config' && key in JSON.parse(c.body)) {
          if (++n === 1) return await slowDef.promise;
          return n === 2 ? makeJsonResponse(200, { ok: true, result: 'config_saved' }) : makeJsonResponse(500, { ok: false, error: 'internal_error' });
        }
        return makeJsonResponse(200, { ok: true });
      });
      await hs.flushMicrotasks();
      const el = hs.$(id);
      el[prop] = v1; el.dispatchEvent({ type: 'change', target: el }); // req1 (slow)
      el[prop] = v2; el.dispatchEvent({ type: 'change', target: el }); // req2 (queued behind req1 per CONCURRENCY-008)
      await hs.flushMicrotasks();
      const singleFlightWhileSlow = (n === 1);
      hs.timers.list().filter(t => t.ms <= 600).forEach(t => hs.timers.clearTimeout(t.id));
      slowDef.resolve(makeJsonResponse(200, { ok: true, result: 'config_saved' }));
      await hs.flushMicrotasks();
      check(`[CONCURRENCY-028][CONCURRENCY-008] #${id} serializes req2 behind slow req1 (peak=1, drains n=2)`, singleFlightWhileSlow && n === 2);
      el[prop] = v3; el.dispatchEvent({ type: 'change', target: el }); // req3 -> 500
      await hs.flushMicrotasks();
      checkEq(`[CONCURRENCY-028] #${id} failed req3 rolls back to newer req2 (${v2}), never stale req1 (${v1})`, v2, el[prop]);
    }
  },

  async 'CONCURRENCY-029'({ html, scriptSrc, check, checkEq }) {
    const clock = { now: 1700000000000 };
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      return makeJsonResponse(200, { ok: true, result: 'key_sent' });
    }, { clock });
    await h.flushMicrotasks();

    // 1. Per-button holdTimer: lifting/blurring button B MUST NOT cancel button A's active holdTimer
    const upBtn = h.allElements.find(e => e.dataset.key === '19');
    const downBtn = h.allElements.find(e => e.dataset.key === '20');
    h.fetchCalls.length = 0;
    upBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
    downBtn.dispatchEvent({ type: 'pointerup', button: 0 });
    downBtn.dispatchEvent({ type: 'blur' });
    h.timers.fireAll(t => t.ms === 420);
    await h.flushMicrotasks();
    check('[CONCURRENCY-029] lifting/blurring sibling button never kills active holdTimer on D-pad Up',
      h.fetchCalls.some(c => c.url === '/api/key' && JSON.parse(c.body).code === 19));
    upBtn.dispatchEvent({ type: 'pointerup', button: 0 });

    // 2. Back hold >1s (1100ms): suppressClickUntil armed at pointerup (NOT 550ms) -> sends ONLY [3], NEVER [3, 4]
    const backBtn = h.allElements.find(e => e.dataset.key === '4');
    h.fetchCalls.length = 0;
    backBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
    clock.now += 550;
    h.timers.fireAll(t => t.ms === 550);
    await h.flushMicrotasks();
    clock.now += 600; // Total 1150ms (> 550 + 450ms!)
    backBtn.dispatchEvent({ type: 'pointerup', button: 0 });
    let backSuppressed = false;
    backBtn.dispatchEvent({
      type: 'click',
      detail: 1,
      preventDefault() { backSuppressed = true; },
      stopImmediatePropagation() { backSuppressed = true; },
      stopPropagation() { backSuppressed = true; }
    });
    if (!backSuppressed) await backBtn.click();
    await h.flushMicrotasks();
    const backCodes = h.fetchCalls.filter(c => c.url === '/api/key').map(c => JSON.parse(c.body).code);
    checkEq('[CONCURRENCY-029] holding Back >1s suppresses trailing click', true, backSuppressed);
    checkEq('[CONCURRENCY-029] holding Back >1s sends ONLY KEYCODE_HOME (3)', JSON.stringify([3]), JSON.stringify(backCodes));

    // 3. pointerleave after hold-repeat MUST NOT swallow the next genuine click
    const volUp = h.$('volUpBtn');
    volUp.dispatchEvent({ type: 'pointerdown', button: 0 });
    h.timers.fireAll(t => t.ms === 420);
    await h.flushMicrotasks();
    volUp.dispatchEvent({ type: 'pointerleave' });
    let nextClickSwallowed = false;
    volUp.dispatchEvent({
      type: 'click',
      detail: 1,
      preventDefault() { nextClickSwallowed = true; },
      stopImmediatePropagation() { nextClickSwallowed = true; }
    });
    checkEq('[CONCURRENCY-029] pointerleave never swallows next genuine click', false, nextClickSwallowed);

    // 4. Touchpad tapTimer requires !padDown (no mid-gesture spurious OK)
    await h.$('modePad').click();
    const pad = h.$('touchpad');
    h.fetchCalls.length = 0;
    pad.dispatchEvent({ type: 'pointerdown', clientX: 100, clientY: 100, button: 0, pointerId: 1 });
    pad.dispatchEvent({ type: 'pointerup', clientX: 100, clientY: 100, button: 0, pointerId: 1 }); // arms 220ms tapTimer
    pad.dispatchEvent({ type: 'pointerdown', clientX: 100, clientY: 100, button: 0, pointerId: 2 }); // padDown = true
    h.timers.fireAll(t => t.ms === 220);
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-029] touchpad tapTimer suppressed while padDown===true (0 spurious OK)', 0, h.fetchCalls.length);
    pad.dispatchEvent({ type: 'pointercancel', pointerId: 2 });

    // 5. Non-finite pointer coordinates (NaN / undefined) trigger 0 phantom swipes
    h.fetchCalls.length = 0;
    pad.dispatchEvent({ type: 'pointerdown', clientX: 100, clientY: 100, button: 0, pointerId: 3 });
    pad.dispatchEvent({ type: 'pointermove', clientX: NaN, clientY: 100, pointerId: 3 });
    pad.dispatchEvent({ type: 'pointerup', clientX: undefined, clientY: NaN, pointerId: 3 });
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-029] NaN/undefined pointer coords emit 0 swipes', 0, h.fetchCalls.length);
  },

  async 'CONCURRENCY-030'({ html, scriptSrc, check, checkEq }) {
    const FakeBC = makeBusBroadcastChannel();
    const statusOk = async c => {
      if (c.headers['X-Auth-Token'] !== '123456' && c.headers['X-Auth-Token'] !== '654321') {
        return makeJsonResponse(401, { ok: false, error: 'unauthorized' });
      }
      return makeJsonResponse(200, sampleValidStatus());
    };

    // 1. Tab B login with rememberPin=false NEVER kicks Tab A (rememberPin=true)
    const tabA = createCc7Harness(html, scriptSrc, { BroadcastChannel: FakeBC, fetchHandler: statusOk });
    const tabB = createCc7Harness(html, scriptSrc, { BroadcastChannel: FakeBC, fetchHandler: statusOk });
    tabA.$('pinInput').value = '123456';
    tabA.$('rememberPin').checked = true;
    await tabA.$('pinBtn').click();
    await tabA.flushMicrotasks();
    tabB.lsBacking.set('ambient_home_pin_v3', tabA.lsBacking.get('ambient_home_pin_v3'));
    tabB.$('pinInput').value = '123456';
    tabB.$('rememberPin').checked = false;
    await tabB.$('pinBtn').click();
    await tabB.flushMicrotasks();
    checkEq('[CONCURRENCY-030][SEC-011] rememberPin=false login purges localStorage PIN while keeping sessionStorage', undefined, tabB.lsBacking.get('ambient_home_pin_v3'));
    check('[CONCURRENCY-030] Tab A remains logged in', !tabA.$('appWrap').classList.contains('hidden'));

    // 2. Explicit Logout terminates sibling session-only tab via BroadcastChannel (even without rememberPin!)
    const sTab1 = createCc7Harness(html, scriptSrc, { BroadcastChannel: FakeBC, fetchHandler: statusOk });
    const sTab2 = createCc7Harness(html, scriptSrc, { BroadcastChannel: FakeBC, fetchHandler: statusOk });
    for (const t of [sTab1, sTab2]) {
      t.$('pinInput').value = '123456';
      t.$('rememberPin').checked = false;
      await t.$('pinBtn').click();
      await t.flushMicrotasks();
    }
    check('[CONCURRENCY-030] both session-only tabs authenticated',
      !sTab1.$('appWrap').classList.contains('hidden') && !sTab2.$('appWrap').classList.contains('hidden'));
    await sTab1.$('logoutBtn').click();
    await sTab1.flushMicrotasks();
    await sTab2.flushMicrotasks();
    check('[CONCURRENCY-030] explicit Logout terminates session-only sibling tab via broadcast',
      sTab2.$('appWrap').classList.contains('hidden') && !sTab2.$('loginCard').classList.contains('hidden'));

    // 3. Storage sync cancels pending autoPinTimer (no wrong PIN clobber!)
    const tAuto = createCc7Harness(html, scriptSrc, { BroadcastChannel: FakeBC, fetchHandler: statusOk });
    tAuto.$('pinInput').value = '999999';
    tAuto.$('pinInput').dispatchEvent({ type: 'input', target: tAuto.$('pinInput') });
    check('[CONCURRENCY-030] autoPinTimer armed before sync', tAuto.timers.list().some(t => t.ms === 250));
    tAuto.lsBacking.set('ambient_home_pin_v3', '123456');
    tAuto.window.dispatchEvent({ type: 'storage', key: 'ambient_home_pin_v3', oldValue: null, newValue: '123456' });
    await tAuto.flushMicrotasks();
    tAuto.timers.fireAll(t => t.ms === 250);
    await tAuto.flushMicrotasks();
    check('[CONCURRENCY-030] autoPinTimer cancelled by storage sync (stays logged in with 123456)',
      !tAuto.$('appWrap').classList.contains('hidden') && tAuto.ssBacking.get('ambient_home_pin_v3') === '123456');

    // 4. Manual #pinBtn submit aborts hanging cold-start auto-login fetch
    let firstSig = null, callN = 0;
    const tAbort = createCc7Harness(html, scriptSrc, {
      BroadcastChannel: FakeBC,
      initialStorage: { ambient_home_pin_v3: '123456' },
      fetchHandler: async c => {
        callN++;
        if (callN === 1) { firstSig = c.signal; return await abortPromise(c.signal); }
        return makeJsonResponse(200, sampleValidStatus());
      }
    });
    await tAbort.flushMicrotasks();
    tAbort.$('pinInput').value = '654321';
    await tAbort.$('pinBtn').click();
    await tAbort.flushMicrotasks();
    checkEq('[CONCURRENCY-030] manual #pinBtn submit aborts hanging auto-login fetch', true, !!(firstSig && firstSig.aborted));

    // 5. Failed non-401 login does NOT commit unverified global pin -> subsequent storage sync for same PIN succeeds!
    let failNet = true;
    const tFail = createCc7Harness(html, scriptSrc, {
      BroadcastChannel: FakeBC,
      fetchHandler: async c => {
        if (failNet) throw new TypeError('Failed to fetch');
        return makeJsonResponse(200, sampleValidStatus());
      }
    });
    tFail.$('pinInput').value = '123456';
    await tFail.$('pinBtn').click();
    await tFail.flushMicrotasks();
    check('[CONCURRENCY-030] network-failed login stays on loginCard', !tFail.$('loginCard').classList.contains('hidden'));
    failNet = false;
    tFail.fetchCalls.length = 0;
    tFail.lsBacking.set('ambient_home_pin_v3', '123456');
    tFail.window.dispatchEvent({ type: 'storage', key: 'ambient_home_pin_v3', oldValue: null, newValue: '123456' });
    await tFail.flushMicrotasks();
    check('[CONCURRENCY-030] storage sync with same PIN succeeds after failed non-401 login',
      tFail.fetchCalls.length >= 1 && !tFail.$('appWrap').classList.contains('hidden'));

    // 6. Sibling LS_LOGOUT_KEY while #loginCard visible aborts in-flight login & prevents auth/sessionStorage commit
    let loginSig = null; const loginDef = deferred();
    const tInFlight = createCc7Harness(html, scriptSrc, {
      BroadcastChannel: FakeBC,
      fetchHandler: async c => { loginSig = c.signal; return await loginDef.promise; }
    });
    tInFlight.$('pinInput').value = '123456';
    const pLogin = tInFlight.$('pinBtn').click();
    await tInFlight.flushMicrotasks();
    tInFlight.window.dispatchEvent({ type: 'storage', key: 'ambient_home_logout_pulse_v1', oldValue: null, newValue: JSON.stringify({ type: 'logout', tabId: 'sibling-tab', ts: Date.now(), seq: 1 }) });
    checkEq('[CONCURRENCY-030] external logout aborts in-flight #pinBtn login request', true, !!(loginSig && loginSig.aborted));
    loginDef.resolve(makeJsonResponse(200, sampleValidStatus()));
    await pLogin; await tInFlight.flushMicrotasks();
    check('[CONCURRENCY-030] #appWrap stays hidden & #loginCard visible after external logout during login',
      tInFlight.$('appWrap').classList.contains('hidden') && !tInFlight.$('loginCard').classList.contains('hidden'));
    checkEq('[CONCURRENCY-030] sessionStorage does NOT retain PIN 123456 after external logout', undefined, tInFlight.ssBacking.get('ambient_home_pin_v3'));

    // 7. Two explicit logouts within same ms emit distinct LS_LOGOUT_KEY values (monotonic seq)
    const tSeq = createCc7Harness(html, scriptSrc, { clock: { now: 1700000000000 }, BroadcastChannel: FakeBC, fetchHandler: statusOk });
    tSeq.$('pinInput').value = '123456'; await tSeq.$('pinBtn').click(); await tSeq.flushMicrotasks();
    await tSeq.$('logoutBtn').click();
    const pulse1 = tSeq.lsBacking.get('ambient_home_logout_pulse_v1');
    tSeq.$('pinInput').value = '123456'; await tSeq.$('pinBtn').click(); await tSeq.flushMicrotasks();
    await tSeq.$('logoutBtn').click();
    const pulse2 = tSeq.lsBacking.get('ambient_home_logout_pulse_v1');
    check('[CONCURRENCY-030] same-ms explicit logouts produce distinct LS_LOGOUT_KEY payloads with increasing seq',
      !!pulse1 && !!pulse2 && pulse1 !== pulse2 && JSON.parse(pulse2).seq > JSON.parse(pulse1).seq, `${pulse1} vs ${pulse2}`);
  },

  async 'CONCURRENCY-031'({ html, scriptSrc, check, checkEq }) {
    // 1. Superseded loadStatus aborted & delayed timeout from older request never flips offlineBanner
    let statusN = 0, sig1 = null, actN = 0;
    let act1Sig = null;
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        statusN++;
        if (statusN === 2) { sig1 = c.signal; return await abortPromise(c.signal); }
        return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      }
      if (c.url === '/api/action') {
        actN++;
        if (actN === 1) { act1Sig = c.signal; return await abortPromise(c.signal); }
        return makeJsonResponse(200, { ok: true, result: 'next_wallpaper' });
      }
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();

    // Start superseded loadStatus #2 (hangs), then loadStatus #3 (succeeds)
    h.$('refreshBtn').click();
    await h.flushMicrotasks();
    // Simulate a second status call via online event while #2 is hanging
    h.window.dispatchEvent({ type: 'online' });
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-031] superseded loadStatus fetch aborted cleanly', true, !!(sig1 && sig1.aborted));
    check('[CONCURRENCY-031] online state preserved after superseded status abort', h.$('offlineBanner').classList.contains('hidden'));

    // Start older action #1 (hangs until 8s timeout), newer action #2 returns 200 OK -> fire 8s timeout on #1 -> MUST NOT show offlineBanner!
    const prevWpBtn = h.allElements.find(e => e.dataset && e.dataset.act === 'prev_wallpaper');
    const nextWpBtn = h.allElements.find(e => e.dataset && e.dataset.act === 'next_wallpaper');
    prevWpBtn.click();
    await h.flushMicrotasks();
    await nextWpBtn.click();
    await h.flushMicrotasks();
    h.timers.fireAll(t => t.ms === 8000);
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-031] older hanging action timed out', true, !!(act1Sig && act1Sig.aborted));
    check('[CONCURRENCY-031] delayed timeout of older request does NOT overwrite newer healthy online state',
      h.$('offlineBanner').classList.contains('hidden') && h.$('badge').textContent === 'Полное управление',
      `offlineHidden=${h.$('offlineBanner').classList.contains('hidden')} badge=${h.$('badge').textContent}`);

    // 2. Stale applyLiteState in slow action cannot overwrite fresher telemetry/bridgeAvailable
    const nightDef = deferred();
    const wpListDef = deferred();
    let freshStatus = sampleValidStatus({
      bridgeAvailable: true,
      telemetry: Object.assign({}, sampleValidStatus().telemetry, { socTempC: 54.3 }),
      uploadedWallpapers: [{ name: 'old.jpg', sizeBytes: 1024 }, { name: 'new.jpg', sizeBytes: 2048 }]
    });
    const h2 = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, freshStatus);
      if (c.url === '/api/action') return await nightDef.promise;
      if (c.url === '/api/wallpapers') return await wpListDef.promise;
      return makeJsonResponse(200, { ok: true });
    });
    await h2.flushMicrotasks();

    const pSlowNight = h2.$('nightBtn').click();
    const pSlowWp = h2.$('wpListRefreshBtn').click();
    await h2.flushMicrotasks();
    // Fresh loadStatus arrives while both slow action & slow /api/wallpapers are in-flight
    await h2.$('refreshBtn').click();
    await h2.flushMicrotasks();
    check('[CONCURRENCY-031] fresh status rendered 2 wallpapers including new.jpg',
      h2.$('wpListBox').textContent.includes('new.jpg'));

    // Now stale action resolves with old bridgeAvailable:false & socTempC:82
    nightDef.resolve(makeJsonResponse(200, {
      ok: true,
      result: 'night_updated',
      state: { nightActive: true, nightMode: 'ON', bridgeAvailable: false, socTempC: 82.0 }
    }));
    await pSlowNight;
    // And stale /api/wallpapers resolves with only old.jpg
    wpListDef.resolve(makeJsonResponse(200, { ok: true, wallpapers: [{ name: 'old.jpg', sizeBytes: 1024 }] }));
    await pSlowWp;
    await h2.flushMicrotasks();

    check('[CONCURRENCY-031] stale applyLiteState never overwrites fresher socTempC (stays 54.3°C)',
      h2.$('telHw').textContent.includes('SoC 54.3°C') && !h2.$('telHw').textContent.includes('82.0'),
      h2.$('telHw').textContent);
    checkEq('[CONCURRENCY-031] stale applyLiteState never overwrites fresher bridgeAvailable',
      'Полное управление', h2.$('badge').textContent);
    check('[CONCURRENCY-031] stale /api/wallpapers never overwrites newer loadStatus list (new.jpg preserved)',
      h2.$('wpListBox').textContent.includes('new.jpg'), h2.$('wpListBox').textContent);
  },

  async 'CONCURRENCY-032'({ html, scriptSrc, check, checkEq }) {
    let liteCalls = 0, rebootPosts = 0;
    let liteFail = false, uptimeVal = 500;
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        return makeJsonResponse(200, sampleValidStatus({
          bridgeAvailable: true,
          telemetry: Object.assign({}, sampleValidStatus().telemetry, { uptimeSec: uptimeVal })
        }));
      }
      if (c.url === '/api/status?scope=lite') {
        liteCalls++;
        if (liteFail) throw new TypeError('Connection refused');
        return makeJsonResponse(200, { ok: true, uptimeSec: uptimeVal });
      }
      if (c.url === '/api/action' && JSON.parse(c.body).action === 'reboot') {
        rebootPosts++;
        return makeJsonResponse(200, { ok: true, message: 'reboot_sent' });
      }
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();
    check('[CONCURRENCY-032] 25s lite poll armed before reboot', h.timers.list().some(t => t.ms === 25000));

    // Confirm Reboot
    await h.$('rebootBtn').click();
    await h.createdElements.filter(e => e.id === 'rebootConfirmBtn').pop().click();
    await h.flushMicrotasks();

    checkEq('[CONCURRENCY-032] 0 pending 25s lite-poll timers after startRebootWatch()', 0,
      h.timers.list().filter(t => t.ms === 25000).length);
    checkEq('[CONCURRENCY-032] #rebootBtn disabled while rebootWatching===true', true, h.$('rebootBtn').disabled);
    await h.$('rebootBtn').click();
    checkEq('[CONCURRENCY-032] duplicate Reboot POST blocked during watch', 1, rebootPosts);

    // Reboot ping sees TV offline -> #rebootBanner shown, #offlineBanner stays hidden, 0 25s polls rearmed
    liteFail = true;
    liteCalls = 0;
    h.timers.fireAll(t => t.ms === 5000);
    await h.flushMicrotasks();
    check('[CONCURRENCY-032] #offlineBanner stays hidden while #rebootBanner active',
      !h.$('rebootBanner').classList.contains('hidden') && h.$('offlineBanner').classList.contains('hidden'));
    checkEq('[CONCURRENCY-032] 0 25s lite polls rearmed during reboot watch', 0,
      h.timers.list().filter(t => t.ms === 25000).length);

    // Dismissing banner re-enables #rebootBtn and resumes 25s poll
    await h.$('rebootBannerHide').click();
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-032] #rebootBtn re-enabled after banner dismissal', false, h.$('rebootBtn').disabled);
    check('[CONCURRENCY-032] 25s lite poll resumes after banner dismissal', h.timers.list().some(t => t.ms === 25000));
  },

  async 'PERF-002'({ html, scriptSrc, check, checkEq }) {
    const N = 2000;
    const apps = Array.from({ length: N }, (_, i) => ({
      package: `com.perf.app${i}`,
      label: `App ${i}`,
      virtual: false,
      pinned: i < 5,
      hidden: false,
      canForceStop: true
    }));
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        return makeJsonResponse(200, sampleValidStatus({
          bridgeAvailable: true,
          apps,
          allApps: apps,
          uploadedWallpapers: [{ name: 'wp1.jpg', sizeBytes: 1024 }]
        }));
      }
      return makeJsonResponse(200, { ok: true, result: 'launched' });
    });
    await h.flushMicrotasks();

    // 1. Event delegation: 0 per-item onclick / addEventListener on dynamic buttons
    const firstCard = h.$('appsBox').children[0];
    const firstLaunch = firstCard && firstCard.children[0];
    const firstInfo = firstCard && firstCard.children[1];
    const firstKill = firstCard && firstCard.children[2];
    check('[PERF-002] #appsBox uses event delegation (0 per-item button listeners)',
      !!firstLaunch && firstLaunch.onclick === null && firstLaunch._listeners.size === 0 &&
      firstInfo.onclick === null && firstInfo._listeners.size === 0 &&
      firstKill.onclick === null && firstKill._listeners.size === 0);

    // Clicking delegated launch button still dispatches /api/launch
    h.fetchCalls.length = 0;
    await firstLaunch.click();
    await h.flushMicrotasks();
    checkEq('[PERF-002] delegated launch button fires POST /api/launch',
      JSON.stringify({ package: 'com.perf.app0' }), h.fetchCalls[0] && h.fetchCalls[0].body);

    // 2. Windowed rendering at 2,000 apps caps initial DOM cards <= 250 (not 2,000!)
    const initialCards = Array.from(h.$('appsBox').children).filter(c => c.classList.contains('app-item'));
    check('[PERF-002] #appsBox windows 2,000 apps to <= 250 mounted cards initially',
      initialCards.length > 0 && initialCards.length <= 250, `mounted=${initialCards.length}`);

    // 3. Unchanged status refresh diffs/skips full rebuild (0 new DOM nodes, preserves exact card node identity)
    const createdBeforeRefresh = h.createdElements.length;
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    const refreshDelta = h.createdElements.length - createdBeforeRefresh;
    check('[PERF-002] unchanged 2,000-app status refresh skips rebuild (<= 4 created nodes & preserves card identity)',
      refreshDelta <= 4 && h.$('appsBox').children[0] === firstCard, `delta=${refreshDelta}`);

    // 4. Dock Editor windows 2,000 rows & uses event delegation (0 per-row button listeners)
    await h.$('toggleDockEdit').click();
    const dockRows = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
    check('[PERF-002] #dockEditor windows 2,000 apps to <= 250 rows initially',
      dockRows.length > 0 && dockRows.length <= 250, `dockRows=${dockRows.length}`);
    const dockPin = dockRows[0] && dockRows[0].children[1];
    check('[PERF-002] #dockEditor uses event delegation (0 per-row button listeners)',
      !!dockPin && dockPin.onclick === null && dockPin._listeners.size === 0);

    // 5. Search across all 2,000 apps finds item #1999 cleanly without destroying unchanged DOM nodes
    await h.$('toggleDockEdit').click(); // back to apps view
    h.$('appSearch').value = 'App 199';
    h.$('appSearch').dispatchEvent({ type: 'input', target: h.$('appSearch') });
    h.timers.fireAll(t => t.ms > 0 && t.ms <= 200);
    const match1999Node = Array.from(h.$('appsBox').children).find(c => c.textContent.includes('App 1999'));
    check('[PERF-002] search across 2,000 apps locates App 1999', !!match1999Node);
    h.$('appSearch').value = 'App 1999';
    h.$('appSearch').dispatchEvent({ type: 'input', target: h.$('appSearch') });
    h.timers.fireAll(t => t.ms > 0 && t.ms <= 200);
    check('[PERF-002] refining search preserves unchanged App 1999 card DOM identity',
      h.$('appsBox').children.length === 1 && h.$('appsBox').children[0] === match1999Node);
  },

  async 'PROTO-006'({ html, scriptSrc, check, checkEq }) {
    const fracModes = [
      { w: 1920, h: 1080, fps: 24, refreshRate: 23.976, refreshRateStr: '23.976' },
      { w: 1920, h: 1080, fps: 24, refreshRate: 24.0, refreshRateStr: '24' },
      { w: 1920, h: 1080, fps: 30, refreshRate: 29.97, refreshRateStr: '29.97' },
      { w: 1920, h: 1080, fps: 30, refreshRate: 30.0, refreshRateStr: '30' },
      { w: 1920, h: 1080, fps: 60, refreshRate: 59.94, refreshRateStr: '59.94' },
      { w: 1920, h: 1080, fps: 60, refreshRate: 60.0, refreshRateStr: '60' }
    ];
    let liteFps = 24;
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        return makeJsonResponse(200, sampleValidStatus({
          bridgeAvailable: true,
          displayModes: fracModes,
          activeDisplayFps: 24,
          activeDisplayRefreshRate: 23.976
        }));
      }
      if (c.url === '/api/status?scope=lite') {
        return makeJsonResponse(200, { ok: true, bridgeAvailable: true, activeDisplayFps: liteFps });
      }
      if (c.url === '/api/action') {
        const b = JSON.parse(c.body);
        return makeJsonResponse(200, {
          ok: true,
          state: { activeDisplayFps: b.fps, activeDisplayRefreshRate: b.refreshRate, activeDisplayRefreshRateStr: b.refreshRateStr }
        });
      }
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();

    const labels = Array.from(h.$('afrRow').children).map(b => b.textContent);
    checkEq('[PROTO-006] renders all 7 distinct cinema & integer AFR labels',
      JSON.stringify(['AFR Авто', '23.976 Гц', '24 Гц', '29.97 Гц', '30 Гц', '59.94 Гц', '60 Гц']),
      JSON.stringify(labels));
    const btn23976 = h.$('afrRow').children[1];
    const btn24 = h.$('afrRow').children[2];
    const btn60 = h.$('afrRow').children[6];
    check('[PROTO-006] highlights ONLY 23.976 Гц (not 24 Гц) when activeDisplayRefreshRate=23.976',
      btn23976.getAttribute('aria-pressed') === 'true' && btn24.getAttribute('aria-pressed') === 'false');

    // statusLiteJson() emits integer activeDisplayFps=24 only: must preserve 23.976 Гц, yet update on 60 Hz!
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[PROTO-006] lite poll activeDisplayFps=24 preserves 23.976 Гц (does not flip to 24 Гц)',
      btn23976.getAttribute('aria-pressed') === 'true' && btn24.getAttribute('aria-pressed') === 'false');
    liteFps = 60;
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[PROTO-006] lite poll activeDisplayFps=60 updates active rate away from 23.976 Гц',
      btn23976.getAttribute('aria-pressed') === 'false' && btn60.getAttribute('aria-pressed') === 'true');

    h.fetchCalls.length = 0;
    await btn23976.click();
    await h.flushMicrotasks();
    const sent23976 = JSON.parse(h.fetchCalls[0].body);
    checkEq('[PROTO-006] clicking 23.976 Гц sends exact fractional contract',
      JSON.stringify({ action: 'afr', refreshRateStr: '23.976', refreshRate: 23.976, fps: 24 }),
      JSON.stringify(sent23976));

    // AFR Auto (0) works cleanly
    h.fetchCalls.length = 0;
    await h.$('afrRow').children[0].click();
    await h.flushMicrotasks();
    const sentAuto = JSON.parse(h.fetchCalls[0].body);
    checkEq('[PROTO-006] clicking AFR Авто sends rate 0', 0, sentAuto.fps);
    checkEq('[PROTO-006] clicking AFR Авто sends refreshRateStr "0"', '0', sentAuto.refreshRateStr);
    checkEq('[PROTO-006] AFR Авто highlighted active', 'true', h.$('afrRow').children[0].getAttribute('aria-pressed'));

    // Integer-only legacy TV displayModes still compatible
    const hInt = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        return makeJsonResponse(200, sampleValidStatus({
          bridgeAvailable: true,
          displayModes: [{ w: 1920, h: 1080, fps: 24 }, { w: 1920, h: 1080, fps: 60 }],
          activeDisplayFps: 60
        }));
      }
      return makeJsonResponse(200, { ok: true });
    });
    await hInt.flushMicrotasks();
    checkEq('[PROTO-006] integer-only TV renders ["AFR Авто","24 Гц","60 Гц"]',
      JSON.stringify(['AFR Авто', '24 Гц', '60 Гц']),
      JSON.stringify(Array.from(hInt.$('afrRow').children).map(b => b.textContent)));
    checkEq('[PROTO-006] integer-only TV highlights 60 Гц', 'true', hInt.$('afrRow').children[2].getAttribute('aria-pressed'));

    // 6-decimal string-only refreshRateStr/activeDisplayRefreshRateStr (matching Kotlin RemoteApiHelpers.formatRefreshRate)
    const hDec6 = makeAuthHarness(html, scriptSrc, async c => c.url === '/api/status'
      ? makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true, displayModes: [{ w: 1920, h: 1080, refreshRateStr: '23.976024' }, { w: 1920, h: 1080, refreshRateStr: '59.940060' }], activeDisplayRefreshRateStr: '59.940060' }))
      : makeJsonResponse(200, { ok: true }));
    await hDec6.flushMicrotasks();
    checkEq('[PROTO-006] 6-decimal string refresh rates parsed cleanly',
      JSON.stringify(['AFR Авто', '23.976 Гц', '59.94 Гц']), JSON.stringify(Array.from(hDec6.$('afrRow').children).map(b => b.textContent)));
    checkEq('[PROTO-006] 6-decimal activeDisplayRefreshRateStr highlights 59.94 Гц', 'true', hDec6.$('afrRow').children[2] && hDec6.$('afrRow').children[2].getAttribute('aria-pressed'));
  },

  async 'PROTO-007'({ html, scriptSrc, check, checkEq }) {
    let backupResp = makeRawTextResponse(200, '{"schemaVersion":3}');
    let shotResp = makeBlobResponse(200, padBytes(PNG_MAGIC_BYTES, 64), 'image/png');
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      if (c.url === '/api/backup') return backupResp;
      if (c.url === '/api/screenshot') return shotResp;
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();

    // 1. apiRaw() 200 clears offline state, 408 sets offline state
    h.window.dispatchEvent({ type: 'offline' });
    check('[PROTO-007] offlineBanner shown before apiRaw 200 test', !h.$('offlineBanner').classList.contains('hidden'));
    await h.$('exportBtn').click();
    await h.flushMicrotasks();
    check('[PROTO-007] apiRaw() 200 OK clears offlineBanner & restores badge',
      h.$('offlineBanner').classList.contains('hidden') && h.$('badge').textContent === 'Полное управление');

    backupResp = makeJsonResponse(408, { ok: false, error: 'request_timeout' });
    await h.$('exportBtn').click();
    await h.flushMicrotasks();
    check('[PROTO-007] apiRaw() HTTP 408 sets offlineBanner & badge "Нет связи"',
      !h.$('offlineBanner').classList.contains('hidden') && h.$('badge').textContent === 'Нет связи');

    // 2. Non-PNG error HTML returned with 200 OK rejected BEFORE opening screenshot modal (0 blob URLs)
    const urlsBeforeBad = h.createdUrls.size;
    shotResp = makeBlobResponse(200, new TextEncoder().encode('<html><body>500 Error</body></html>'), 'text/html');
    await h.$('shotBtn').click();
    await h.flushMicrotasks();
    check('[PROTO-007] non-PNG HTML rejected locally without opening modal', h.$('modalBg').classList.contains('hidden'));
    checkEq('[PROTO-007] non-PNG HTML creates 0 blob URLs', urlsBeforeBad, h.createdUrls.size);

    // 3. >8 MiB screenshot rejected locally without opening modal
    shotResp = {
      ok: true,
      status: 200,
      headers: { get() { return null; } },
      async blob() {
        return {
          size: 8 * 1024 * 1024 + 1,
          type: 'image/png',
          slice() { return { async arrayBuffer() { return padBytes(PNG_MAGIC_BYTES, 8); } }; },
          async arrayBuffer() { return padBytes(PNG_MAGIC_BYTES, 8); }
        };
      }
    };
    await h.$('shotBtn').click();
    await h.flushMicrotasks();
    check('[PROTO-007] >8 MiB screenshot rejected locally', h.$('modalBg').classList.contains('hidden'));

    // 4. Valid PNG attaches img.onerror that revokes URL & closes modal on decode failure
    shotResp = makeBlobResponse(200, padBytes(PNG_MAGIC_BYTES, 128), 'image/png');
    await h.$('shotBtn').click();
    await h.flushMicrotasks();
    check('[PROTO-007] valid PNG opens screenshot modal', !h.$('modalBg').classList.contains('hidden'));
    const shotImg = h.createdElements.filter(e => e.tagName === 'IMG' && e.classList.contains('shot-img')).pop();
    const imgUrl = shotImg && shotImg.src;
    check('[PROTO-007] screenshot img has onerror handler attached', !!(shotImg && typeof shotImg.onerror === 'function'));
    shotImg.onerror();
    check('[PROTO-007] img.onerror closes modal & revokes blob URL',
      h.$('modalBg').classList.contains('hidden') && h.revokedUrls.includes(imgUrl));

    // 5. Download click uses deferred revokeObjectURL grace (not revoked synchronously on closeModal)
    await h.$('shotBtn').click();
    await h.flushMicrotasks();
    h.downloadClicks.length = 0;
    const dlBtn = h.createdElements.filter(e => e.id === 'shotDlBtn').pop();
    await dlBtn.click();
    const dlHref = h.downloadClicks[0] && h.downloadClicks[0].href;
    check('[PROTO-007] screenshot download triggered with blob URL', !!(dlHref && dlHref.startsWith('blob:')));
    const closeBtn = h.createdElements.filter(e => e.id === 'modalCloseBtn').pop();
    await closeBtn.click();
    check('[PROTO-007] download URL NOT revoked synchronously on immediate modal close', !h.revokedUrls.includes(dlHref));
    h.timers.fireAll(t => t.ms >= 1000 && t.ms <= 3000);
    check('[PROTO-007] download URL revoked after grace delay (0 leaks)', h.revokedUrls.includes(dlHref));

    // 6. URL.createObjectURL exception caught cleanly (no uncaught throw, modal stays closed)
    const origCreate = h.sandbox.URL.createObjectURL;
    h.sandbox.URL.createObjectURL = () => { throw new Error('createObjectURL failed'); };
    let createThrew = false;
    try {
      await h.$('shotBtn').click();
      await h.flushMicrotasks();
    } catch (_) {
      createThrew = true;
    } finally {
      h.sandbox.URL.createObjectURL = origCreate;
    }
    checkEq('[PROTO-007] createObjectURL throw caught cleanly', false, createThrew);
    check('[PROTO-007] modal stays hidden on createObjectURL throw', h.$('modalBg').classList.contains('hidden'));
  },

  async 'UX-006'({ html, check }) {
    const css = extractCss(html);
    check('[UX-006] .grid6 uses responsive auto-fit minmax(min(100%, ...), 1fr) columns', /\.grid6\{[^}]*grid-template-columns:repeat\(auto-fit,minmax\(min\(100%,/.test(css));
    check('[UX-006] .grid6 button sets min-width:0 (no grid-track overflow overlap at 200% zoom)', /\.grid6 button\{[^}]*min-width:0\b/.test(css));
    check('[UX-006] .row inputs define usable wrapping flex-basis & min-width:min(100%,...)', /\.row\s*>\s*input:not\(\[type=range\]\):not\(\[type=checkbox\]\)[^\{]*\{[^}]*flex:1 1 [0-9.]+rem[^}]*min-width:min\(100%,/.test(css));
    for (const id of ['urlIn', 'cityIn', 'macIn', 'wolNameIn', 'nightStartIn', 'nightEndIn']) {
      const m = new RegExp(`<input[^>]*id="${id}"[^>]*>`, 'i').exec(html);
      check(`[UX-006] #${id} removes rigid inline style="flex:1" that collapses innerWidth to 0 at 200% zoom`, !!m && !/style="[^"]*flex\s*:\s*1\b/i.test(m[0]), m ? m[0] : 'missing');
    }
    check('[LEGAL-003] Open-Meteo CC BY 4.0 clickable attribution & Free API non-commercial notice present',
      /<a\b[^>]*href="https:\/\/open-meteo\.com\/"[^>]*rel="noopener noreferrer"/i.test(html) &&
      /<a\b[^>]*href="https:\/\/creativecommons\.org\/licenses\/by\/4\.0\/"[^>]*rel="noopener noreferrer"/i.test(html));
    check('[LEGAL-003] 0 external http(s):// subresource tags (script/link/img/iframe)',
      !/<(?:script|link|img|iframe)\b[^>]*(?:src|href)\s*=\s*["']https?:\/\//i.test(html));
  },

  async 'UX-007'({ html, scriptSrc, check }) {
    const css = extractCss(html);
    check('[UX-007] #telNet has min-width:0 and overflow-wrap:anywhere', /#telNet\{[^}]*min-width:0[^}]*overflow-wrap:anywhere/.test(css));
    check('[UX-007] #telMeta has min-width:0 and overflow-wrap:anywhere', /#telMeta[^\{]*\{[^}]*min-width:0[^}]*overflow-wrap:anywhere/.test(css));
    check('[UX-007] .toast enforces flex-wrap:wrap, overflow-wrap:anywhere, and overflow-x:hidden',
      /\.toast\{[^}]*flex-wrap:wrap[^}]*overflow-x:hidden[^}]*overflow-wrap:anywhere/.test(css) || /\.toast\{[^}]*flex-wrap:wrap[^}]*overflow-wrap:anywhere[^}]*overflow-x:hidden/.test(css));
    check('[UX-007] .toast button keeps flex-shrink:0 so Undo never collapses/clips off-screen', /\.toast button\{[^}]*flex-shrink:0/.test(css));
    check('[UX-007] .toast-msg wraps long unbroken strings with min-width:0 & overflow-wrap:anywhere', /\.toast-msg\{[^}]*min-width:0[^}]*overflow-wrap:anywhere/.test(css));
    check('[UX-007] .toast.has-action stacks vertically with overflow:hidden & bounded max-height so Undo never clips', /\.toast\.has-action\{[^}]*flex-direction:column[^}]*flex-wrap:nowrap[^}]*overflow:hidden[^}]*max-height:min\(/.test(css));
    check('[UX-007] .toast.has-action .toast-msg bounds scrollable message height (flex:0 1 auto, min-height:0, overflow-y:auto)', /\.toast\.has-action \.toast-msg\{[^}]*flex:0 1 auto[^}]*min-height:0[^}]*max-height:min\([^}]*overflow-y:auto/.test(css));
    check('[UX-007] .toast.has-action button aligns cleanly inside toast bounds', /\.toast\.has-action button\{[^}]*align-self:flex-end/.test(css));
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ allApps: [{ package: 'com.long.app', label: 'ОченьДлинноеСплошноеИмяПриложенияБезПробеловTV', virtual: false, pinned: false, hidden: false }] }));
      if (c.url === '/api/dock') return makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' });
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks(); await h.$('toggleDockEdit').click();
    const row = Array.from(h.$('dockEditor').children).find(c => c.classList.contains('dock-row'));
    await row.children[4].click(); await h.flushMicrotasks();
    const toastKids = Array.from(h.$('toast').children);
    const msgEl = toastKids.find(c => c.classList && c.classList.contains('toast-msg'));
    const undoBtn = toastKids.find(c => c.tagName === 'BUTTON' && c.textContent === 'Отменить');
    check('[UX-007] action toast mounts long unbroken text inside .toast-msg', !!(msgEl && msgEl.textContent.includes('ОченьДлинноеСплошноеИмяПриложенияБезПробеловTV')));
    check('[UX-007] action toast keeps Отменить button visible as sibling flex item', !!undoBtn);
  },

  async 'BUG-080'({ html, scriptSrc, check, checkEq }) {
    let undoAvail = true, undoDisables = true, undoPort = 8765;
    const h = makeAuthHarness(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ backupUndoAvailable: undoAvail, hasBackupUndo: undoAvail, backupUndoDisablesWebRemote: undoAvail ? undoDisables : false, backupUndoWebRemotePort: undoAvail ? undoPort : null, webRemotePort: 8765 }));
      if (c.url === '/api/backup/rollback') { undoAvail = false; return makeJsonResponse(200, { ok: true, result: 'backup_rolled_back', message: 'backup_rolled_back' }); }
      return makeJsonResponse(200, { ok: true });
    });
    const lastModalDesc = () => (h.createdElements.filter(e => e.id === 'modalDesc').pop()?.textContent || '');
    await h.flushMicrotasks();
    check('[BUG-080] #backupUndoRow visible before rollback', !h.$('backupUndoRow').classList.contains('hidden'));
    await h.$('rollbackBackupBtn').click(); await h.flushMicrotasks();
    const disableDesc = lastModalDesc();
    check('[BUG-080] rollback modal warns when rollback disables Web Remote', disableDesc.includes('отключит Web-пульт') && disableDesc.includes('оборвётся'), disableDesc);
    await h.createdElements.filter(e => e.id === 'rollbackCancelBtn').pop().click(); await h.flushMicrotasks();
    undoDisables = false; undoPort = 9095;
    await h.$('refreshBtn').click(); await h.flushMicrotasks();
    await h.$('rollbackBackupBtn').click(); await h.flushMicrotasks();
    const portDesc = lastModalDesc();
    check('[BUG-080] rollback modal warns on Web Remote port change (:9095)', portDesc.includes(':9095') && portDesc.includes('порт Web-пульта'), portDesc);
    await h.createdElements.filter(e => e.id === 'rollbackCancelBtn').pop().click(); await h.flushMicrotasks();
    undoDisables = false; undoPort = 8765;
    await h.$('refreshBtn').click(); await h.flushMicrotasks();
    await h.$('rollbackBackupBtn').click(); await h.flushMicrotasks();
    const cleanDesc = lastModalDesc();
    check('[BUG-080] no spurious disconnect warning when port/enabled unchanged', !cleanDesc.includes('отключит Web-пульт') && !cleanDesc.includes('порт Web-пульта'), cleanDesc);
    await h.createdElements.filter(e => e.id === 'rollbackConfirmBtn').pop().click(); await h.flushMicrotasks();
    checkEq('[BUG-080] #backupUndoRow stays hidden after rollback + loadStatus(false)', true, h.$('backupUndoRow').classList.contains('hidden'));
  }
};

export async function runCc741dOnlyCase(id, ctx) {
  if (!Object.prototype.hasOwnProperty.call(CC7_41D_CASES, id)) return false;
  await CC7_41D_CASES[id](ctx);
  return true;
}

export async function runCc741dSuite(ctx) {
  for (const id of Object.keys(CC7_41D_CASES)) {
    await CC7_41D_CASES[id](ctx);
  }
}
