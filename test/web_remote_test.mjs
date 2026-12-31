import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { createHarness, createTracker, deferred, FakeDocumentFragment, FakeElement, loadWebRemoteHtml, makeJsonResponse, padBytes, sampleValidStatus, TEST_ROOT_DIR } from './web_remote/web_remote_harness.mjs';
import { runSecurityAuthControlsSuite } from './web_remote/suite_security_auth_controls.mjs';
import { runFeaturesV32Suite } from './web_remote/suite_features_v32.mjs';
import { runWave42cSpecsSuite, runWave42c1OnlyCase } from './web_remote/suite_wave42c_specs.mjs';
import { runWave42c2A11yQwSuite, runWave42c2OnlyCase } from './web_remote/suite_wave42c2_a11y_qw.mjs';
import { runCc741dSuite, runCc741dOnlyCase } from './web_remote/suite_cc7_41d.mjs';

function parseArgValue(argv, prefix) {
  for (const arg of argv) {
    if (arg.startsWith(prefix)) return arg.slice(prefix.length).trim();
  }
  return '';
}

function extractCssBlock(html) {
  const m = /<style>([\s\S]*?)<\/style>/i.exec(html);
  return m ? m[1] : '';
}

function abortableWait(signal) {
  return new Promise((_, reject) => {
    const err = new Error('Aborted');
    err.name = 'AbortError';
    if (signal && signal.aborted) { reject(err); return; }
    if (signal && typeof signal.addEventListener === 'function') {
      signal.addEventListener('abort', () => reject(err));
    }
  });
}

const LANE3_CASES = {
  async 'SEC-011'({ html, scriptSrc, check, checkEq }) {
    let firstFail = true;
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '111111' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          if (firstFail) {
            firstFail = false;
            return makeJsonResponse(503, { ok: false, error: 'service_unavailable' });
          }
          if (c.headers['X-Auth-Token'] === '222222' || c.headers['X-Auth-Token'] === '333333') {
            return makeJsonResponse(200, sampleValidStatus());
          }
          return makeJsonResponse(401, { ok: false, error: 'unauthorized' });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();
    check('[SEC-011] initial status failure keeps #loginCard visible', !h.$('loginCard').classList.contains('hidden'));
    checkEq('[SEC-011] #rememberPin initially checked from stored localStorage PIN', true, h.$('rememberPin').checked);

    h.$('rememberPin').checked = false;
    h.$('rememberPin').dispatchEvent({ type: 'change', target: h.$('rememberPin') });
    h.$('pinInput').value = '222222';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();

    check('[SEC-011] login with #rememberPin unchecked enters #appWrap', !h.$('appWrap').classList.contains('hidden'));
    checkEq('[SEC-011] localStorage PIN immediately purged to null when #rememberPin unchecked', false, h.lsBacking.has('ambient_home_pin_v3'));
    checkEq('[SEC-011] sessionStorage retains current tab PIN 222222', '222222', h.ssBacking.get('ambient_home_pin_v3'));

    // Fresh reload with 0 sessionStorage stays on #loginCard
    const hReload = createHarness(html, scriptSrc, {
      initialStorage: Object.fromEntries(h.lsBacking),
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
    });
    await hReload.flushMicrotasks();
    check('[SEC-011] fresh reload after unchecking #rememberPin stays on #loginCard (0 auto-login)',
      !hReload.$('loginCard').classList.contains('hidden') && hReload.fetchCalls.length === 0);

    // Positive control: checking #rememberPin persists PIN, and toggling off later immediately purges localStorage
    hReload.$('rememberPin').checked = true;
    hReload.$('pinInput').value = '333333';
    await hReload.$('pinBtn').click();
    await hReload.flushMicrotasks();
    checkEq('[SEC-011] login with #rememberPin checked persists PIN in localStorage', '333333', hReload.lsBacking.get('ambient_home_pin_v3'));
    hReload.$('rememberPin').checked = false;
    hReload.$('rememberPin').dispatchEvent({ type: 'change', target: hReload.$('rememberPin') });
    checkEq('[SEC-011] toggling #rememberPin off mid-session immediately purges localStorage', false, hReload.lsBacking.has('ambient_home_pin_v3'));

    // Cold auto-login from localStorage seeds sessionStorage once authenticated so unchecking #rememberPin keeps active tab sessionStorage intact
    const hAuto = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '445566' },
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
    });
    await hAuto.flushMicrotasks();
    hAuto.$('rememberPin').checked = false;
    hAuto.$('rememberPin').dispatchEvent({ type: 'change', target: hAuto.$('rememberPin') });
    checkEq('[SEC-011] auto-login from localStorage seeds sessionStorage before #rememberPin uncheck', '445566', hAuto.ssBacking.get('ambient_home_pin_v3'));
    checkEq('[SEC-011] unchecking #rememberPin after auto-login purges localStorage', false, hAuto.lsBacking.has('ambient_home_pin_v3'));
  },

  async 'CONCURRENCY-008'({ html, scriptSrc, check, checkEq }) {
    // 1. Single-flight latest-wins serial queue across instant /api/config controls
    const inFlightByKey = Object.create(null);
    const maxConcByKey = Object.create(null);
    const serverCfg = { wallpaperLocked: false, wallpaperSource: 'ALL', clockStyle: 'THIN', sleepHdmiOff: true };
    const cfgQueue = [];
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus(Object.assign({ sleepHdmiOff: true, wallpaperLocked: false, clockStyle: 'THIN' }, serverCfg)));
        if (c.url === '/api/config') {
          const patch = JSON.parse(c.body || '{}');
          const key = Object.keys(patch)[0];
          inFlightByKey[key] = (inFlightByKey[key] || 0) + 1;
          maxConcByKey[key] = Math.max(maxConcByKey[key] || 0, inFlightByKey[key]);
          const d = deferred();
          cfgQueue.push({ key, val: patch[key], d });
          try {
            return await d.promise;
          } finally {
            inFlightByKey[key]--;
          }
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();

    for (const v of [true, false, true, false, true]) {
      h.$('wpLockChk').checked = v;
      h.$('wpLockChk').dispatchEvent({ type: 'change', target: h.$('wpLockChk') });
    }
    for (const v of ['BUILTIN', 'CUSTOM', 'GRADIENT', 'ONLINE_DAILY']) {
      h.$('wpSourceSel').value = v;
      h.$('wpSourceSel').dispatchEvent({ type: 'change', target: h.$('wpSourceSel') });
    }
    for (const v of ['CINEMA', 'MINIMAL', 'THIN', 'ANALOG']) {
      h.$('clockStyleSel').value = v;
      h.$('clockStyleSel').dispatchEvent({ type: 'change', target: h.$('clockStyleSel') });
    }
    for (const v of [false, true, false]) {
      h.$('sleepHdmiOff').checked = v;
      h.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: h.$('sleepHdmiOff') });
    }
    await h.flushMicrotasks();

    checkEq('[CONCURRENCY-008] max concurrent POST /api/config for wallpaperLocked == 1', 1, maxConcByKey.wallpaperLocked);
    checkEq('[CONCURRENCY-008] max concurrent POST /api/config for wallpaperSource == 1', 1, maxConcByKey.wallpaperSource);
    checkEq('[CONCURRENCY-008] max concurrent POST /api/config for clockStyle == 1', 1, maxConcByKey.clockStyle);
    checkEq('[CONCURRENCY-008] max concurrent POST /api/config for sleepHdmiOff == 1', 1, maxConcByKey.sleepHdmiOff);

    for (let guard = 0; guard < 16 && cfgQueue.length > 0; guard++) {
      const batch = cfgQueue.splice(0, cfgQueue.length).reverse(); // reverse completion order to prove out-of-order immunity
      for (const item of batch) {
        serverCfg[item.key] = item.val;
        item.d.resolve(makeJsonResponse(200, { ok: true, message: 'config_saved' }));
      }
      await h.flushMicrotasks();
    }
    checkEq('[CONCURRENCY-008] final server+UI wallpaperLocked == true', true, serverCfg.wallpaperLocked && h.$('wpLockChk').checked);
    checkEq('[CONCURRENCY-008] final server+UI wallpaperSource == ONLINE_DAILY', 'ONLINE_DAILY', serverCfg.wallpaperSource === 'ONLINE_DAILY' ? h.$('wpSourceSel').value : 'MISMATCH');
    checkEq('[CONCURRENCY-008] final server+UI clockStyle == ANALOG', 'ANALOG', serverCfg.clockStyle === 'ANALOG' ? h.$('clockStyleSel').value : 'MISMATCH');
    checkEq('[CONCURRENCY-008] final server+UI sleepHdmiOff == false', false, serverCfg.sleepHdmiOff || h.$('sleepHdmiOff').checked);

    // 2. Stale GET /api/status aborted/invalidated on POST /api/backup & POST /api/wallpaper + #dockEditor preserved mid-sendDockOp
    let stDef = null, stSig = null, dockDef = null;
    let curCity = 'Москва', curWpSrc = 'BUILTIN';
    const h2 = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          if (stDef) {
            const d = stDef; stDef = null; stSig = c.signal;
            return await Promise.race([d.promise, abortableWait(c.signal)]);
          }
          return makeJsonResponse(200, sampleValidStatus({ weatherCity: curCity, wallpaperSource: curWpSrc, uploadedWallpapers: [{ name: 'w1.jpg', sizeBytes: 1024 }] }));
        }
        if (c.url === '/api/backup') {
          curCity = 'Сочи';
          return makeJsonResponse(200, { ok: true, changed: true, message: 'backup_restored' });
        }
        if (c.url === '/api/wallpaper') {
          curWpSrc = 'ALL';
          return makeJsonResponse(200, { ok: true, message: 'saved_switched_all:web.png' });
        }
        if (c.url === '/api/dock' && dockDef) {
          const d = dockDef; dockDef = null;
          return await d.promise;
        }
        return makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' });
      }
    });
    await h2.flushMicrotasks();

    // (2a) Start slow /api/status, then import backup -> stale status must be aborted!
    const st1 = deferred();
    stDef = st1; stSig = null;
    h2.window.dispatchEvent({ type: 'online' });
    await h2.flushMicrotasks();
    const bkJson = JSON.stringify({ schemaVersion: 3, weather: { cityName: 'Сочи', latitude: 43.6, longitude: 39.7 } });
    h2.$('backupFile').files = [{ name: 'b.json', size: bkJson.length, async text() { return bkJson; } }];
    h2.$('backupFile').dispatchEvent({ type: 'change', target: h2.$('backupFile') });
    await h2.flushMicrotasks();
    await h2.createdElements.filter(e => e.id === 'backupConfirmBtn').pop().click();
    await h2.flushMicrotasks();
    checkEq('[CONCURRENCY-008] POST /api/backup aborts in-flight stale GET /api/status', true, !!(stSig && stSig.aborted));
    st1.resolve(makeJsonResponse(200, sampleValidStatus({ weatherCity: 'Москва', wallpaperSource: 'BUILTIN' })));
    await h2.flushMicrotasks();

    // (2b) Start slow /api/status, then upload wallpaper (saved_switched_all) -> stale status must be aborted!
    const st2 = deferred();
    stDef = st2; stSig = null;
    h2.window.dispatchEvent({ type: 'online' });
    await h2.flushMicrotasks();
    const pngBytes = padBytes([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A], 64);
    h2.$('wpFile').files = [{ name: 'p.png', size: 64, async arrayBuffer() { return pngBytes; } }];
    await h2.$('wpUploadBtn').click();
    await h2.flushMicrotasks();
    checkEq('[CONCURRENCY-008] POST /api/wallpaper aborts in-flight stale GET /api/status', true, !!(stSig && stSig.aborted));
    st2.resolve(makeJsonResponse(200, sampleValidStatus({ weatherCity: 'Сочи', wallpaperSource: 'BUILTIN' })));
    await h2.flushMicrotasks();

    // (2c) While sendDockOp is in-flight, loadStatus() skips rebuilding #dockEditor
    await h2.$('toggleDockEdit').click();
    const row0Before = h2.$('dockEditor').children[0];
    const pendingDock = deferred();
    dockDef = pendingDock;
    const dockClickP = row0Before.children[1].click();
    await h2.flushMicrotasks();
    h2.window.dispatchEvent({ type: 'online' });
    await h2.flushMicrotasks();
    checkEq('[CONCURRENCY-008] loadStatus skips rebuilding #dockEditor while dockOpInFlight', row0Before, h2.$('dockEditor').children[0]);
    pendingDock.resolve(makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' }));
    await dockClickP;
    await h2.flushMicrotasks();

    // (2d) Coalesced q.nextVal + single in-flight POST /api/config invalidated by POST /api/wallpaper & POST /api/backup (0 stale clobbers, 0 post-backup UI desync)
    let cfgDefs = [], srvWp = 'BUILTIN', srvClk = 'THIN';
    const h3 = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ wallpaperSource: srvWp, clockStyle: srvClk }));
        if (c.url === '/api/config') {
          const b = JSON.parse(c.body || '{}');
          const d = deferred(); cfgDefs.push({ b, d });
          return await d.promise;
        }
        if (c.url === '/api/wallpaper') { srvWp = 'ALL'; return makeJsonResponse(200, { ok: true, message: 'saved_switched_all:web.png' }); }
        if (c.url === '/api/backup?dryRun=1') return makeJsonResponse(200, { ok: true, changes: [] });
        if (c.url === '/api/backup') { srvClk = 'MINIMAL'; return makeJsonResponse(200, { ok: true, changed: true, message: 'backup_restored' }); }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h3.flushMicrotasks();
    for (const v of ['CUSTOM', 'GRADIENT']) { h3.$('wpSourceSel').value = v; h3.$('wpSourceSel').dispatchEvent({ type: 'change', target: h3.$('wpSourceSel') }); }
    h3.$('clockStyleSel').value = 'CINEMA'; h3.$('clockStyleSel').dispatchEvent({ type: 'change', target: h3.$('clockStyleSel') });
    await h3.flushMicrotasks();
    const pngBytes2 = padBytes([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A], 64);
    h3.$('wpFile').files = [{ name: 'p2.png', size: 64, async arrayBuffer() { return pngBytes2; } }];
    await h3.$('wpUploadBtn').click();
    const bk3 = JSON.stringify({ schemaVersion: 3, appearance: { clockStyle: 'MINIMAL' } });
    h3.$('backupFile').files = [{ name: 'c.json', size: bk3.length, async text() { return bk3; } }];
    h3.$('backupFile').dispatchEvent({ type: 'change', target: h3.$('backupFile') });
    await h3.flushMicrotasks();
    await h3.createdElements.filter(e => e.id === 'backupConfirmBtn').pop().click();
    await h3.flushMicrotasks();
    h3.timers.fireAll(t => t.ms >= 300 && t.ms <= 450);
    await h3.flushMicrotasks();
    for (const item of cfgDefs.splice(0)) item.d.resolve(makeJsonResponse(200, { ok: true, message: 'config_saved' }));
    await h3.flushMicrotasks();
    checkEq('[CONCURRENCY-008] coalesced pre-upload q.nextVal never dispatches stale POST /api/config after saved_switched_all', 0, cfgDefs.length);
    checkEq('[CONCURRENCY-008] #wpSourceSel stays ALL after stale in-flight + coalesced drain', 'ALL', h3.$('wpSourceSel').value);
    checkEq('[CONCURRENCY-008] post-backup loadStatus syncs #clockStyleSel to MINIMAL despite prior in-flight toggle', 'MINIMAL', h3.$('clockStyleSel').value);

    // (2e) Per-key queue isolation: saved_switched_all never drops concurrent #clockStyleSel/#wpLockChk, and /api/wallpaper/select cancels queued #wpSourceSel
    let q4 = [], s4Wp = 'BUILTIN', s4Clk = 'THIN', afterSelWpPosts = [];
    let selectedYet = false;
    const h4 = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ wallpaperSource: s4Wp, clockStyle: s4Clk, wallpaperLocked: false, uploadedWallpapers: [{ name: 'hero.png', sizeBytes: 512 }] }));
        if (c.url === '/api/config') {
          const b = JSON.parse(c.body || '{}');
          if ('wallpaperLocked' in b) return makeJsonResponse(500, { ok: false, error: 'storage_write_failed' });
          if (selectedYet && b.wallpaperSource) afterSelWpPosts.push(b.wallpaperSource);
          const d = deferred(); q4.push({ b, d, sig: c.signal }); return await Promise.race([d.promise, abortableWait(c.signal)]);
        }
        if (c.url === '/api/wallpaper') { s4Wp = 'ALL'; return makeJsonResponse(200, { ok: true, message: 'saved_switched_all:p.png' }); }
        if (c.url === '/api/wallpaper/select') { selectedYet = true; s4Wp = 'ALL'; return makeJsonResponse(200, { ok: true, message: 'wallpaper_selected:hero.png' }); }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h4.flushMicrotasks();
    for (const v of ['CINEMA', 'ANALOG']) { h4.$('clockStyleSel').value = v; h4.$('clockStyleSel').dispatchEvent({ type: 'change', target: h4.$('clockStyleSel') }); }
    for (const v of ['CUSTOM', 'GRADIENT']) { h4.$('wpSourceSel').value = v; h4.$('wpSourceSel').dispatchEvent({ type: 'change', target: h4.$('wpSourceSel') }); }
    await h4.flushMicrotasks();
    const selBtn = Array.from(h4.$('wpListBox').children[0].children).find(x => x.dataset && x.dataset.wpAct === 'select');
    await selBtn.click();
    h4.$('wpFile').files = [{ name: 'p4.png', size: 64, async arrayBuffer() { return pngBytes2; } }];
    await h4.$('wpUploadBtn').click();
    h4.$('wpLockChk').checked = true; h4.$('wpLockChk').dispatchEvent({ type: 'change', target: h4.$('wpLockChk') });
    await h4.flushMicrotasks();
    checkEq('[CONCURRENCY-008] failing #wpLockChk rolls back to false despite concurrent saved_switched_all', false, h4.$('wpLockChk').checked);
    for (let g = 0; g < 4 && q4.length > 0; g++) {
      for (const it of q4.splice(0)) { if (!it.sig || !it.sig.aborted) { if (it.b.clockStyle) s4Clk = it.b.clockStyle; if (it.b.wallpaperSource) s4Wp = it.b.wallpaperSource; } it.d.resolve(makeJsonResponse(200, { ok: true, message: 'config_saved' })); }
      await h4.flushMicrotasks();
    }
    checkEq('[CONCURRENCY-008] concurrent coalesced #clockStyleSel ANALOG commits without cross-key drop', 'ANALOG', s4Clk === 'ANALOG' ? h4.$('clockStyleSel').value : 'DROPPED');
    checkEq('[CONCURRENCY-008] /api/wallpaper/select cancels queued GRADIENT so wallpaperSource stays ALL', 'ALL:0', `${h4.$('wpSourceSel').value}:${afterSelWpPosts.length}`);
  },

  async 'CONCURRENCY-018'({ html, scriptSrc, check, checkEq }) {
    let srvCity = 'Казань', srvMac = 'AA:BB:CC:DD:EE:FF', srvUndo = false, srvUptime = 7200, liteFail = false;
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          return makeJsonResponse(200, sampleValidStatus({
            weatherCity: srvCity,
            wolMac: srvMac,
            backupUndoAvailable: srvUndo,
            hasBackupUndo: srvUndo,
            telemetry: Object.assign({}, sampleValidStatus().telemetry, { uptimeSec: srvUptime })
          }));
        }
        if (c.url === '/api/status?scope=lite') {
          if (liteFail) throw new TypeError('LAN unreachable');
          return makeJsonResponse(200, { ok: true, bridgeAvailable: true, uptimeSec: srvUptime });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();

    // 1. User dirties #cityIn without saving; Tab 1 mutates server MAC & backupUndo; Tab 2 visibilitychange -> visible
    h.$('cityIn').value = 'Екатеринбург';
    h.$('cityIn').dispatchEvent({ type: 'input', target: h.$('cityIn') });
    srvCity = 'Тверь';
    srvMac = '10:20:30:40:50:60';
    srvUndo = true;
    h.fetchCalls.length = 0;
    h.document.visibilityState = 'hidden';
    h.document.dispatchEvent({ type: 'visibilitychange' });
    h.document.visibilityState = 'visible';
    h.document.dispatchEvent({ type: 'visibilitychange' });
    await h.flushMicrotasks();

    check('[CONCURRENCY-018] visibilitychange -> visible triggers full GET /api/status',
      h.fetchCalls.some(c => c.url === '/api/status'));
    checkEq('[CONCURRENCY-018] non-dirty #macIn syncs from full refresh on focus return', '10:20:30:40:50:60', h.$('macIn').value);
    check('[CONCURRENCY-018] #backupUndoRow syncs from full refresh on focus return', !h.$('backupUndoRow').classList.contains('hidden'));
    checkEq('[CONCURRENCY-018] dirty unsaved #cityIn is NEVER overwritten by full refresh', 'Екатеринбург', h.$('cityIn').value);

    // 2. LAN drop (navigator.onLine stays true) -> lite poll fails -> reconnect + TV uptimeSec drop triggers full /api/status
    liteFail = true;
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[CONCURRENCY-018] LAN drop marks #offlineBanner visible', !h.$('offlineBanner').classList.contains('hidden'));

    liteFail = false;
    srvUptime = 45; // TV rebooted
    srvMac = 'AA:11:22:33:44:55';
    h.fetchCalls.length = 0;
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[CONCURRENCY-018] loadStatusLite reconnect/uptime-drop triggers full GET /api/status',
      h.fetchCalls.some(c => c.url === '/api/status'));
    checkEq('[CONCURRENCY-018] non-lite #macIn updated after LAN reconnect', 'AA:11:22:33:44:55', h.$('macIn').value);

    // 3. window 'storage' events synchronize kbdToggle and modePad across tabs
    h.lsBacking.set('ambient_home_kbd_on_v1', '0');
    h.window.dispatchEvent({ type: 'storage', key: 'ambient_home_kbd_on_v1', newValue: '0' });
    checkEq('[CONCURRENCY-018] storage event syncs #kbdToggle aria-pressed=false', 'false', h.$('kbdToggle').getAttribute('aria-pressed'));

    h.lsBacking.set('ambient_home_nav_mode_v1', 'pad');
    h.window.dispatchEvent({ type: 'storage', key: 'ambient_home_nav_mode_v1', newValue: 'pad' });
    checkEq('[CONCURRENCY-018] storage event syncs #modePad aria-selected=true', 'true', h.$('modePad').getAttribute('aria-selected'));
    check('[CONCURRENCY-018] storage event reveals #padBox', !h.$('padBox').classList.contains('hidden'));
  },

  async 'CONCURRENCY-019'({ html, scriptSrc, check, checkEq }) {
    let hiddenSet = new Set(['com.hidden.app']);
    let holdPostHideStatus = false;
    let postHideStatusDef = null;
    const dockCalls = [];
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          const snapHidden = Array.from(hiddenSet);
          const allApps = sampleValidStatus().allApps.map(a => Object.assign({}, a, { hidden: hiddenSet.has(a.package) }));
          const resp = makeJsonResponse(200, sampleValidStatus({
            allApps,
            layout: { dockOrder: ['org.smarttube.stable', 'ru.kinopoisk.tv'], pinned: ['org.smarttube.stable'], hidden: snapHidden }
          }));
          if (holdPostHideStatus) {
            holdPostHideStatus = false;
            postHideStatusDef = deferred();
            return await Promise.race([postHideStatusDef.promise, abortableWait(c.signal)]);
          }
          return resp;
        }
        if (c.url === '/api/dock') {
          const b = JSON.parse(c.body || '{}');
          dockCalls.push(b);
          if (b.op === 'hide') { hiddenSet.add(b.package); holdPostHideStatus = true; }
          if (b.op === 'unhide') hiddenSet.delete(b.package);
          return makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();
    await h.$('toggleDockEdit').click();

    const kpRow = Array.from(h.$('dockEditor').children).find(r => r.textContent && r.textContent.includes('Кинопоиск'));
    const hideBtn = kpRow && Array.from(kpRow.children).find(b => b.dataset && b.dataset.dockAction === 'hide');
    const hideP = hideBtn.click();
    await h.flushMicrotasks();

    check('[CONCURRENCY-019] post-hide /api/status is currently in-flight', postHideStatusDef !== null);
    const undoBtn = Array.from(h.$('toast').children).find(b => b.tagName === 'BUTTON' && b.textContent === 'Отменить');
    check('[CONCURRENCY-019] hide toast displays Отменить button', !!undoBtn);

    // Click 'Отменить' WHILE post-hide loadStatus(false) is still pending!
    const unhideP = undoBtn ? undoBtn.click() : Promise.resolve();
    await h.flushMicrotasks();

    checkEq('[CONCURRENCY-019] clicking Отменить dispatches POST /api/dock {op:"unhide"} immediately',
      2, dockCalls.length);
    checkEq('[CONCURRENCY-019] second dock op is unhide for ru.kinopoisk.tv',
      'unhide:ru.kinopoisk.tv', dockCalls[1] ? `${dockCalls[1].op}:${dockCalls[1].package}` : 'MISSING');

    // Resolve stale post-hide /api/status with hidden=['ru.kinopoisk.tv'] -> must NOT overwrite restored app!
    if (postHideStatusDef) {
      const staleAll = sampleValidStatus().allApps.map(a => Object.assign({}, a, { hidden: a.package === 'ru.kinopoisk.tv' || a.package === 'com.hidden.app' }));
      postHideStatusDef.resolve(makeJsonResponse(200, sampleValidStatus({
        allApps: staleAll,
        layout: { dockOrder: ['org.smarttube.stable'], pinned: ['org.smarttube.stable'], hidden: ['ru.kinopoisk.tv', 'com.hidden.app'] }
      })));
    }
    await Promise.all([hideP, unhideP]);
    await h.flushMicrotasks();

    const kpRowAfter = Array.from(h.$('dockEditor').children).find(r => r.textContent && r.textContent.includes('Кинопоиск'));
    check('[CONCURRENCY-019] stale post-hide status never overwrites unhidden Кинопоиск',
      !!(kpRowAfter && !kpRowAfter.textContent.includes('[скрыто]')), kpRowAfter ? kpRowAfter.textContent : 'missing');
  },

  async 'BUG-030'({ html, scriptSrc, check, checkEq }) {
    let statusCalls = 0;
    let firstPending = true;
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          statusCalls++;
          if (firstPending) {
            firstPending = false;
            return await abortableWait(c.signal);
          }
          return makeJsonResponse(200, sampleValidStatus());
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();
    checkEq('[BUG-030] initial auto-login GET /api/status started', 1, statusCalls);
    check('[BUG-030] #appWrap still hidden while initial status in-flight', h.$('appWrap').classList.contains('hidden'));

    // Hide tab mid-flight -> aborts initial status
    h.document.visibilityState = 'hidden';
    h.document.dispatchEvent({ type: 'visibilitychange' });
    await h.flushMicrotasks();

    // Return tab to visible -> MUST resume pending initial auto-login and transition to #appWrap!
    h.document.visibilityState = 'visible';
    h.document.dispatchEvent({ type: 'visibilitychange' });
    await h.flushMicrotasks();

    checkEq('[BUG-030] returning visible dispatches second GET /api/status', 2, statusCalls);
    check('[BUG-030] auto-login completes and transitions to #appWrap',
      !h.$('appWrap').classList.contains('hidden') && h.$('loginCard').classList.contains('hidden'));

    // Negative 1: explicit logout must NOT auto-login on visibilitychange
    await h.$('logoutBtn').click();
    await h.flushMicrotasks();
    const afterLogoutCalls = statusCalls;
    h.document.visibilityState = 'hidden';
    h.document.dispatchEvent({ type: 'visibilitychange' });
    h.document.visibilityState = 'visible';
    h.document.dispatchEvent({ type: 'visibilitychange' });
    await h.flushMicrotasks();
    checkEq('[BUG-030] explicit logout sends 0 status requests on visibilitychange', afterLogoutCalls, statusCalls);

    // Negative 2: 401 invalid-PIN rejection must NOT auto-login on visibilitychange
    let unauthCalls = 0;
    const h401 = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '999999' },
      fetchHandler: async c => {
        if (c.url === '/api/status') { unauthCalls++; return makeJsonResponse(401, { ok: false, error: 'unauthorized' }); }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h401.flushMicrotasks();
    checkEq('[BUG-030] initial 401 attempted once', 1, unauthCalls);
    h401.document.visibilityState = 'hidden';
    h401.document.dispatchEvent({ type: 'visibilitychange' });
    h401.document.visibilityState = 'visible';
    h401.document.dispatchEvent({ type: 'visibilitychange' });
    await h401.flushMicrotasks();
    checkEq('[BUG-030] 401 rejected PIN never retries on visibilitychange', 1, unauthCalls);
  },

  async 'BUG-048'({ check }) {
    const rbPath = path.resolve(TEST_ROOT_DIR, '..', 'extras', 'root-bridge', 'README.md');
    const md = fs.readFileSync(rbPath, 'utf8');
    const optAIdx = md.indexOf('### Option A');
    const preOptA = optAIdx >= 0 ? md.slice(0, optAIdx) : md;
    const optBIdx = md.indexOf('### Option B');
    const optBSection = (optBIdx >= 0 && optAIdx > optBIdx) ? md.slice(optBIdx, optAIdx) : '';

    check('[BUG-048] Option B / shared pre-Option-A steps install /data/adb/ambient_remote_bridge.sh with 0700 root:root & trap cleanup',
      preOptA.includes('/data/adb/ambient_remote_bridge.sh') &&
      /chown\s+0:0\s+\/data\/adb\/ambient_remote_bridge\.sh/.test(preOptA) &&
      /chmod\s+0?700\s+\/data\/adb\/ambient_remote_bridge\.sh/.test(preOptA) &&
      preOptA.includes('trap '));
    check('[BUG-048] Option B service.d daemon is immune to SIGHUP (trap HUP / nohup) and supervised',
      (/(?:trap\s+['"]{2}\s+HUP|nohup)/.test(optBSection)) && /\bwhile\b/.test(optBSection));
    check('[BUG-048] Option B introduces zero /system writes',
      !optBSection.includes('remount') && !optBSection.includes('/system/etc/init'));
    check('[BUG-048] push commands work from both standalone exported root (extras/root-bridge) and monorepo (launcher/extras/root-bridge)',
      md.includes('extras/root-bridge') && !/adb\s+-s\s+<TV_IP>:5555\s+push\s+launcher\/extras\/root-bridge\//.test(md));
    check('[BUG-048] preserves AVB/dm-verity warning, restorecon, and EXIT trap in Option A',
      md.includes('dm-verity') && md.includes('restorecon') && !/&&\s*mount -o ro,remount \//.test(md));
  },

  async 'PERF-003'({ html, scriptSrc, check, checkEq }) {
    const rafQueue = [];
    let rafIdSeq = 1;
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      requestAnimationFrame: fn => { const id = rafIdSeq++; rafQueue.push({ id, fn }); return id; },
      cancelAnimationFrame: id => { const idx = rafQueue.findIndex(x => x.id === id); if (idx >= 0) rafQueue.splice(idx, 1); },
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }))
    });
    await h.flushMicrotasks();
    await h.$('modePad').click();

    const pad = h.$('touchpad');
    let rectCalls = 0;
    let setPropCalls = 0;
    pad.getBoundingClientRect = () => {
      rectCalls++;
      return { left: 10, top: 20, width: 300, height: 200 };
    };
    const origSetProp = pad.style.setProperty.bind(pad.style);
    pad.style.setProperty = (k, v) => {
      if (k === '--px' || k === '--py') setPropCalls++;
      return origSetProp(k, v);
    };

    h.fetchCalls.length = 0;
    pad.dispatchEvent({ type: 'pointerdown', clientX: 40, clientY: 60, pointerId: 1, button: 0 });
    const rectOnDown = rectCalls;
    const propOnDown = setPropCalls;
    checkEq('[PERF-003] pointerdown caches bounding rect once', 1, rectOnDown);

    for (let i = 1; i <= 60; i++) {
      pad.dispatchEvent({ type: 'pointermove', clientX: 40 + i * 3, clientY: 60 + i, pointerId: 1 });
    }
    checkEq('[PERF-003] 60 pointermove events make 0 getBoundingClientRect calls', 0, rectCalls - rectOnDown);
    checkEq('[PERF-003] 60 pointermove events coalesce synchronous style mutations to 0 before rAF', 0, setPropCalls - propOnDown);
    check('[PERF-003] at most 1 requestAnimationFrame scheduled for 60 pointermove events', rafQueue.length <= 1);

    while (rafQueue.length > 0) rafQueue.shift().fn(16.67);
    check('[PERF-003] total style property writes across 60-event swipe <= 4 (RecalcStyleCount <= 4)', setPropCalls <= 4, `setPropCalls=${setPropCalls}`);
    check('[PERF-003] touchpad 48px gesture step still dispatches DPAD_RIGHT (key 22)',
      h.fetchCalls.some(c => c.url === '/api/key' && JSON.parse(c.body).code === 22));

    pad.dispatchEvent({ type: 'pointerup', clientX: 220, clientY: 120, pointerId: 1 });
    check('[PERF-003] pointerup cleans up pad-active class', !pad.classList.contains('pad-active'));
  },

  async 'PERF-004'({ html, scriptSrc, check, checkEq }) {
    let apps = Array.from({ length: 220 }, (_, i) => ({
      package: `com.app.item${i}`,
      label: `App ${i}`,
      virtual: false,
      pinned: i < 4,
      hidden: false
    }));
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          return makeJsonResponse(200, sampleValidStatus({
            apps,
            allApps: apps,
            layout: { dockOrder: apps.map(a => a.package), pinned: apps.filter(a => a.pinned).map(a => a.package), hidden: [] }
          }));
        }
        if (c.url === '/api/dock') {
          const b = JSON.parse(c.body || '{}');
          if (b.op === 'unpin') apps = apps.map(a => a.package === b.package ? Object.assign({}, a, { pinned: false }) : a);
          return makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();
    await h.$('toggleDockEdit').click();

    const ed = h.$('dockEditor');
    const firstPinBtn = ed.children[0].children[1];
    h.document.activeElement = firstPinBtn;

    let dockAppendCalls = 0;
    const origAppend = ed.appendChild.bind(ed);
    ed.appendChild = child => { dockAppendCalls++; return origAppend(child); };

    // Unchanged status refresh while focus is inside #dockEditor -> MUST short-circuit with 0 DOM mutations!
    h.window.dispatchEvent({ type: 'online' });
    await h.flushMicrotasks();

    checkEq('[PERF-004] unchanged refresh with focus inside #dockEditor performs 0 DOM rebuilds', 0, dockAppendCalls);
    checkEq('[PERF-004] activeElement button reference preserved intact without rebuild', firstPinBtn, h.document.activeElement);

    // Negative criterion: real dock mutation changing sig rebuilds and restores focus to matching button
    await firstPinBtn.click();
    await h.flushMicrotasks();
    check('[PERF-004] real dock unpin mutation rebuilds #dockEditor', dockAppendCalls > 0);
    checkEq('[PERF-004] focus restored to matching pkg/action button after real dock rebuild',
      'com.app.item0:pin',
      h.document.activeElement && h.document.activeElement.dataset
        ? `${h.document.activeElement.dataset.pkg}:${h.document.activeElement.dataset.dockAction}`
        : 'LOST');
  },

  async 'PERF-006'({ html, scriptSrc, check, checkEq }) {
    const apps1000 = Array.from({ length: 1000 }, (_, i) => ({
      package: `org.tv.pkg${i}`,
      label: `TV App ${i}`,
      virtual: false,
      pinned: i < 3
    })).concat([{ package: 'com.will.ambienthome.shortcut.wol', label: 'WOL', virtual: true }]);

    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ apps: apps1000, allApps: apps1000 }));
        return makeJsonResponse(200, { ok: true, result: 'url_opened' });
      }
    });

    // Instrument #appsBox.appendChild BEFORE status resolves to verify DocumentFragment batching
    const appsBox = h.$('appsBox');
    let appsBoxAppends = 0;
    let sawFragmentOnAppsBox = false;
    const origAppsAppend = appsBox.appendChild.bind(appsBox);
    appsBox.appendChild = node => {
      appsBoxAppends++;
      if (node instanceof FakeDocumentFragment) sawFragmentOnAppsBox = true;
      return origAppsAppend(node);
    };

    await h.flushMicrotasks();

    check('[PERF-006] initial 1,000-app sync keeps #urlPkgSel lazy (<= 2 option nodes instead of 1,001)',
      h.$('urlPkgSel').children.length <= 2, `options=${h.$('urlPkgSel').children.length}`);
    check('[PERF-006] initial 1,000-app load keeps created DOM nodes <= 1,500',
      h.createdElements.length <= 1500, `created=${h.createdElements.length}`);
    check('[PERF-006] syncContainerChildren batches #appsBox insertions via DocumentFragment (1 appendChild)',
      sawFragmentOnAppsBox && appsBoxAppends === 1, `appends=${appsBoxAppends} frag=${sawFragmentOnAppsBox}`);

    // Focusing #urlPkgSel materializes the 1,000 non-virtual apps via DocumentFragment and excludes virtual shortcut
    h.$('urlPkgSel').dispatchEvent({ type: 'focus', target: h.$('urlPkgSel') });
    checkEq('[PERF-006] focusing #urlPkgSel materializes default + 1,000 non-virtual options', 1001, h.$('urlPkgSel').children.length);
    h.$('urlPkgSel').value = 'org.tv.pkg42';
    h.$('urlPkgSel').dispatchEvent({ type: 'change', target: h.$('urlPkgSel') });
    h.fetchCalls.length = 0;
    h.$('urlIn').value = 'https://example.com/watch';
    await h.$('openUrlBtn').click();
    await h.flushMicrotasks();
    checkEq('[PERF-006] selected lazy package sent cleanly in POST /api/open_url',
      JSON.stringify({ url: 'https://example.com/watch', package: 'org.tv.pkg42' }),
      h.fetchCalls[0] && h.fetchCalls[0].body);
  },

  async 'UX-001'({ html, scriptSrc, check, checkEq }) {
    let locked = true;
    const h = createHarness(html, scriptSrc, {
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          if (locked) return makeJsonResponse(429, { ok: false, error: 'rate_limited' }, { 'Retry-After': '2' });
          return makeJsonResponse(200, sampleValidStatus());
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    h.$('pinInput').value = '000000';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();

    checkEq('[UX-001] #pinBtn disabled during 429 lockout', true, h.$('pinBtn').disabled);
    checkEq('[UX-001] #pinBtn has aria-disabled="true" during 429 lockout', 'true', h.$('pinBtn').getAttribute('aria-disabled'));

    // Advance 2x 1s lockout ticks to reach 0
    h.timers.fireAll(t => t.ms === 1000);
    h.timers.fireAll(t => t.ms === 1000);
    await h.flushMicrotasks();

    checkEq('[UX-001] #pinBtn.disabled cleared to false after lockout expiry', false, h.$('pinBtn').disabled);
    checkEq('[UX-001] #pinBtn aria-disabled removed (null) after lockout expiry', null, h.$('pinBtn').getAttribute('aria-disabled'));

    locked = false;
    h.$('pinInput').value = '739104';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    check('[UX-001] #pinBtn logs in cleanly after 429 lockout expiry', !h.$('appWrap').classList.contains('hidden'));
  },

  async 'UX-002'({ html, check }) {
    const css = extractCssBlock(html);
    check('[UX-002] .grid2 uses rem-aware responsive auto-fit minmax(min(100%, ...rem), 1fr)',
      /\.grid2\{[^}]*grid-template-columns:repeat\(auto-fit,minmax\(min\(100%,[0-9.]+rem\),1fr\)\)/.test(css));
    check('[UX-002] .grid2 button wraps multi-line text (white-space:normal; overflow-wrap:anywhere; 0 nowrap)',
      /\.grid2 button\{[^}]*white-space:normal[^}]*overflow-wrap:anywhere/.test(css) &&
      !/\.grid2 button\{[^}]*white-space:nowrap/.test(css));
    check('[UX-002] .nav3 uses rem-aware auto-fit columns and .nav3 button wraps cleanly without text bleed',
      /\.nav3\{[^}]*grid-template-columns:repeat\(auto-fit,minmax\(min\(100%,[0-9.]+rem\),1fr\)\)/.test(css) &&
      /\.nav3 button\{[^}]*white-space:normal[^}]*overflow-wrap:anywhere/.test(css));
    check('[UX-002] .app-item allows flex-wrap and .app-item .launch wraps multi-line labels at 200% zoom',
      /\.app-item\{[^}]*flex-wrap:wrap/.test(css) &&
      /\.app-item \.launch\{[^}]*white-space:normal[^}]*overflow-wrap:anywhere/.test(css) &&
      !/\.app-item \.launch\{[^}]*white-space:nowrap/.test(css));
    check('[UX-002] #mobNav uses rem-aware auto-fit columns and .mob-nav button wraps cleanly without single-letter ellipsis',
      /\.mob-nav\{[^}]*grid-template-columns:repeat\(auto-fit,minmax\(min\(100%,[0-9.]+rem\),1fr\)\)/.test(css) &&
      /\.mob-nav button\{[^}]*white-space:normal[^}]*overflow-wrap:anywhere/.test(css) &&
      !/\.mob-nav button\{[^}]*white-space:nowrap/.test(css));
  },

  async 'UX-003'({ html, scriptSrc, check, checkEq }) {
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
        if (c.url === '/api/action') {
          const b = JSON.parse(c.body || '{}');
          if (b.action === 'hdmi_sleep') return makeJsonResponse(200, { ok: true, message: 'sleep_sent' });
          if (b.action === 'hdmi_wake') return makeJsonResponse(200, { ok: true, message: 'wake_sent' });
        }
        if (c.url === '/api/dock') return makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' });
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();

    // 1. Trigger HDMI sleep action toast -> verify >= 20s WCAG 2.2.1 window, polite live announcement with action & shortcut, and 1-Tab reachability
    h.document.activeElement = h.$('hdmiSleepBtn');
    await h.$('hdmiSleepBtn').click();
    await h.createdElements.filter(e => e.id === 'confirmOkBtn').pop().click();
    await h.flushMicrotasks();

    const srTxt = h.$('srStatus').textContent;
    check('[UX-003] #srStatus polite live region announces action label Пробудить and keyboard hint (Alt+Z)',
      srTxt.includes('Пробудить') && srTxt.includes('Alt+Z'), srTxt);
    const actionToastTimers = h.timers.list().filter(t => t.ms >= 15000 && t.ms !== 25000);
    check('[UX-003] interactive action toast gives >= 20s WCAG 2.2.1 timing window',
      actionToastTimers.some(t => t.ms >= 20000), JSON.stringify(h.timers.list().map(t => t.ms)));
    check('[UX-003] interactive action toast includes explicit close/dismiss button',
      Array.from(h.$('toast').children).some(c => c.tagName === 'BUTTON' && c.getAttribute('aria-label') === 'Закрыть уведомление'));

    // Pressing Tab once from opener jumps directly to the toast's primary action button (<= 1 keypress instead of 39-72!)
    let tabPrevented = false;
    h.document.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false, preventDefault() { tabPrevented = true; } });
    check('[UX-003] 1 Tab press from opener focuses toast action button Пробудить directly',
      tabPrevented && h.document.activeElement && h.document.activeElement.textContent === 'Пробудить');

    // Escape inside focused action toast dismisses toast and returns focus to opener without trapping
    h.document.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {} });
    checkEq('[UX-003] Escape dismisses focused action toast and restores focus to #hdmiSleepBtn',
      h.$('hdmiSleepBtn'), h.document.activeElement);

    // 2. Dock hide action toast (focused button disabled in withBusy + DOM rebuilt by renderDockEditor): 1-Tab jumps into #toast, Escape returns to rebuilt row button, and Alt+Z triggers Undo
    let hiddenSet = new Set(['com.hidden.app']);
    let curCity = 'Москва';
    let curMac = 'AA:BB:CC:DD:EE:FF';
    const h2 = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          const base = sampleValidStatus({ bridgeAvailable: true, weatherCity: curCity, wolMac: curMac });
          const allApps = base.allApps.map(a => Object.assign({}, a, { hidden: hiddenSet.has(a.package) }));
          return makeJsonResponse(200, Object.assign({}, base, {
            allApps,
            layout: Object.assign({}, base.layout, { hidden: Array.from(hiddenSet) })
          }));
        }
        if (c.url === '/api/dock') {
          const b = JSON.parse(c.body || '{}');
          if (b.op === 'hide' && b.package) hiddenSet.add(b.package);
          if (b.op === 'unhide' && b.package) hiddenSet.delete(b.package);
          return makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' });
        }
        if (c.url === '/api/config') {
          const b = JSON.parse(c.body || '{}');
          if ('weatherCity' in b) curCity = b.weatherCity;
          if ('wolMac' in b) curMac = b.wolMac;
          return makeJsonResponse(200, { ok: true, message: 'config_saved' });
        }
        if (c.url === '/api/backup?dryRun=1') return makeJsonResponse(200, { ok: true, changes: [] });
        if (c.url === '/api/backup') return makeJsonResponse(200, { ok: true, changed: true, message: 'backup_restored' });
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h2.flushMicrotasks();

    await h2.$('toggleDockEdit').click();
    const row = Array.from(h2.$('dockEditor').children).find(r => r.textContent && r.textContent.includes('Кинопоиск'));
    const hideBtn = Array.from(row.children).find(b => b.dataset && b.dataset.dockAction === 'hide');
    hideBtn.focus();
    await hideBtn.click();
    await h2.flushMicrotasks();

    let dockTabPrev = false;
    h2.document.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false, preventDefault() { dockTabPrev = true; } });
    check('[UX-003] 1 Tab press after Dock Hide DOM rebuild focuses toast Отменить button directly',
      dockTabPrev && h2.document.activeElement && h2.document.activeElement.textContent === 'Отменить');

    h2.document.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {} });
    check('[UX-003] Escape from Dock Hide toast restores focus to rebuilt live #dockEditor row button (not BODY)',
      !!(h2.document.activeElement && h2.document.activeElement.isConnected && h2.document.activeElement.dataset && h2.document.activeElement.dataset.pkg === 'ru.kinopoisk.tv'));

    // Re-trigger Dock Hide for Alt+Z check (unhide first, then hide)
    await h2.document.activeElement.click();
    await h2.flushMicrotasks();
    const rowAgain = Array.from(h2.$('dockEditor').children).find(r => r.textContent && r.textContent.includes('Кинопоиск'));
    const hideAgain = Array.from(rowAgain.children).find(b => b.dataset && b.dataset.dockAction === 'hide');
    await hideAgain.click();
    await h2.flushMicrotasks();
    h2.fetchCalls.length = 0;
    let altZPrevented = false;
    h2.document.dispatchEvent({ type: 'keydown', key: 'z', code: 'KeyZ', altKey: true, ctrlKey: false, metaKey: false, preventDefault() { altZPrevented = true; } });
    await h2.flushMicrotasks();
    check('[UX-003] Alt+Z shortcut triggers Dock Undo (unhide) in 1 keypress',
      altZPrevented && h2.fetchCalls.some(c => c.url === '/api/dock' && JSON.parse(c.body).op === 'unhide'));

    // 3. Clear City (#saveCityBtn & Enter in #cityIn), Clear MAC (#saveMacBtn), and Backup Import (#importBtn): 1-Tab + Escape focus round-trip
    h2.$('cityIn').value = '';
    h2.$('saveCityBtn').focus();
    await h2.$('saveCityBtn').click();
    await h2.flushMicrotasks();
    let cityTabPrev = false;
    h2.document.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false, preventDefault() { cityTabPrev = true; } });
    check('[UX-003] 1 Tab press after Clear City focuses toast Отменить directly',
      cityTabPrev && h2.document.activeElement && h2.document.activeElement.textContent === 'Отменить');
    h2.document.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {} });
    checkEq('[UX-003] Escape from Clear City toast restores focus to #saveCityBtn', h2.$('saveCityBtn'), h2.document.activeElement);

    h2.$('macIn').value = '';
    h2.$('saveMacBtn').focus();
    await h2.$('saveMacBtn').click();
    await h2.flushMicrotasks();
    let macTabPrev = false;
    h2.document.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false, preventDefault() { macTabPrev = true; } });
    check('[UX-003] 1 Tab press after Clear MAC focuses toast Отменить directly',
      macTabPrev && h2.document.activeElement && h2.document.activeElement.textContent === 'Отменить');
    h2.document.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {} });
    checkEq('[UX-003] Escape from Clear MAC toast restores focus to #saveMacBtn', h2.$('saveMacBtn'), h2.document.activeElement);

    const bkStr = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'MINIMAL' } });
    h2.$('importBtn').focus();
    h2.$('backupFile').files = [{ name: 'u.json', size: bkStr.length, async text() { return bkStr; } }];
    h2.$('backupFile').dispatchEvent({ type: 'change', target: h2.$('backupFile') });
    await h2.flushMicrotasks();
    await h2.createdElements.filter(e => e.id === 'backupConfirmBtn').pop().click();
    await h2.flushMicrotasks();
    let impTabPrev = false;
    h2.document.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false, preventDefault() { impTabPrev = true; } });
    check('[UX-003] 1 Tab press after Backup Import focuses toast Откатить directly',
      impTabPrev && h2.document.activeElement && h2.document.activeElement.textContent === 'Откатить');
    h2.document.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {} });
    checkEq('[UX-003] Escape from Backup Import toast restores focus to #importBtn', h2.$('importBtn'), h2.document.activeElement);
  },

  async 'LEGAL-003'({ html, scriptSrc, check, checkEq }) {
    const h = createHarness(html, scriptSrc);
    const wc = h.$('weatherCredit');
    check('[LEGAL-003] #weatherCredit element present', !!wc);
    const txt = wc ? wc.textContent : '';
    check('[LEGAL-003] #weatherCredit preserves Open-Meteo.com (CC BY 4.0) credit & states Free API non-commercial (<10 000/day) terms',
      txt.includes('Weather data by Open-Meteo.com (CC BY 4.0)') &&
      txt.includes('Free API') &&
      txt.includes('некоммерческого') &&
      (txt.includes('10 000') || txt.includes('10,000')), txt);
    const links = wc ? Array.from(wc.children).filter(c => c.tagName === 'A') : [];
    const omLink = links.find(a => a.getAttribute('href') === 'https://open-meteo.com/');
    const ccLink = links.find(a => a.getAttribute('href') === 'https://creativecommons.org/licenses/by/4.0/');
    check('[LEGAL-003] clickable link to https://open-meteo.com/ with target="_blank" rel="noopener noreferrer"',
      !!(omLink && omLink.getAttribute('target') === '_blank' && omLink.getAttribute('rel') === 'noopener noreferrer'));
    check('[LEGAL-003] clickable link to https://creativecommons.org/licenses/by/4.0/ with target="_blank" rel="noopener noreferrer"',
      !!(ccLink && ccLink.getAttribute('target') === '_blank' && ccLink.getAttribute('rel') === 'noopener noreferrer'));
    checkEq('[LEGAL-003] zero Bing changes in web_remote.html (LEGAL-001 respected)', false, /HPImageArchive/i.test(html));
  },

  async 'PROTO-010'({ check }) {
    const ruPath = path.resolve(TEST_ROOT_DIR, '..', 'README.md');
    const enPath = path.resolve(TEST_ROOT_DIR, '..', 'README.en.md');
    for (const [label, fp] of [['README.md', ruPath], ['README.en.md', enPath]]) {
      const txt = fs.readFileSync(fp, 'utf8');
      check(`[PROTO-010] ${label} removes invalid night_toggle/on/off/auto shorthand`,
        !txt.includes('`night_toggle`/`on`/`off`/`auto`'));
      for (const act of ['`night_toggle`', '`night_on`', '`night_off`', '`night_auto`']) {
        check(`[PROTO-010] ${label} lists literal action ${act}`, txt.includes(act));
      }
      check(`[PROTO-010] ${label} documents sleep_timer minutes (0..240)`,
        /`sleep_timer`\s*\([^)]*`minutes`[^)]*0\.\.240/.test(txt));
      check(`[PROTO-010] ${label} documents select_wallpaper & delete_wallpaper name/filename parameter`,
        /`select_wallpaper`[^\n]*`delete_wallpaper`\s*\([^)]*`name`\s*\/\s*`filename`/.test(txt));
      check(`[PROTO-010] ${label} documents volume_set percent (0..100), dryRun=1, and new /api/config keys`,
        txt.includes('`percent`') && txt.includes('dryRun=1') && txt.includes('`nightDimPercent`') && txt.includes('`useSunSchedule`'));
    }
  },

  async 'UX-QW-02'({ html, scriptSrc, check, checkEq }) {
    const css = extractCssBlock(html);
    check('[UX-QW-02] @media (max-width:899px) keeps #appHeader h1 compact single-line',
      /@media\s*\(max-width:899px\)\{[\s\S]*?#appHeader h1\{[^}]*flex-wrap:nowrap/.test(css));

    const hMob = createHarness(html, scriptSrc, {
      mobileViewport: true,
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
    });
    await hMob.flushMicrotasks();

    const telDet = hMob.$('telDetails');
    check('[UX-QW-02] #telCard contains <details id="telDetails"> collapsible summary strip',
      !!(telDet && telDet.tagName === 'DETAILS' && hMob.$('telSummary')));
    checkEq('[UX-QW-02] #telDetails collapses to 1-row summary by default on mobile (<900px)', false, !!(telDet && telDet.open));
    check('[UX-QW-02] collapsed mobile telemetry summary shows Wi-Fi dBm, SoC °C, and #refreshBtn',
      !!(hMob.$('telSummary') &&
      hMob.$('telSummary').textContent.includes('-52 dBm') &&
      hMob.$('telSummary').textContent.includes('54.3°C') &&
      hMob.$('refreshBtn')));

    const hDesk = createHarness(html, scriptSrc, {
      mobileViewport: false,
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
    });
    await hDesk.flushMicrotasks();
    checkEq('[UX-QW-02] #telDetails stays expanded by default on desktop (>=900px)', true, !!(hDesk.$('telDetails') && hDesk.$('telDetails').open));

    // Above-the-fold mobile Vol-/Mute/Vol+ & Play/Pause thumb bar while keeping all #mediaCard IDs intact
    for (const id of ['mobQuickMedia', 'mobVolDownBtn', 'mobMuteBtn', 'mobVolUpBtn', 'mobPlayPauseBtn', 'muteBtn', 'volDownBtn', 'volSlider', 'volUpBtn', 'volVal']) {
      check(`[UX-QW-02] #${id} present in DOM`, !!hMob.$(id));
    }
    hMob.fetchCalls.length = 0;
    if (hMob.$('mobVolUpBtn')) await hMob.$('mobVolUpBtn').click();
    if (hMob.$('mobMuteBtn')) await hMob.$('mobMuteBtn').click();
    if (hMob.$('mobPlayPauseBtn')) await hMob.$('mobPlayPauseBtn').click();
    await hMob.flushMicrotasks();
    const acts = hMob.fetchCalls.filter(c => c.url === '/api/action').map(c => JSON.parse(c.body).action);
    check('[UX-QW-02] mobile thumb bar dispatches volume_step, volume_mute, and media_play_pause',
      acts.includes('volume_step') && acts.includes('volume_mute') && acts.includes('media_play_pause'), JSON.stringify(acts));
  },

  async 'UX-QW-03'({ html, scriptSrc, check, checkEq }) {
    const savedAtMs = Date.UTC(2026, 11, 26, 18, 30, 0);
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          return makeJsonResponse(200, sampleValidStatus({
            backupUndoAvailable: true,
            hasBackupUndo: true,
            backupUndoSummary: 'Экран: Док · Обои: Встроенные фото · Избранных: 3',
            backupUndoSavedAtMs: savedAtMs
          }));
        }
        if (c.url === '/api/backup?dryRun=1' && c.method === 'POST') {
          return makeJsonResponse(200, {
            ok: true,
            dryRun: true,
            hasChanges: true,
            changes: [
              { key: 'appearance.homeMode', label: 'Режим главного экрана', before: 'Док', after: 'Сетка' },
              { key: 'appearance.dimPercent', label: 'Затемнение обоев', before: '22%', after: '50%' }
            ],
            warnings: ['wol.mac'],
            disablesWebRemote: true
          });
        }
        if (c.url === '/api/backup' && c.method === 'POST') {
          return makeJsonResponse(200, { ok: true, changed: true, message: 'backup_restored' });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();

    // 1. Selecting backup file calls read-only POST /api/backup?dryRun=1 and renders 'Было → Станет' diff + localized warnings
    h.fetchCalls.length = 0;
    const candidateJson = JSON.stringify({
      schemaVersion: 3,
      appearance: { homeMode: 'GRID', dimPercent: 50 },
      webRemote: { enabled: false, port: 8765 }
    });
    h.$('backupFile').files = [{ name: 'cand.json', size: candidateJson.length, async text() { return candidateJson; } }];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();

    checkEq('[UX-QW-03] selecting backup file calls read-only POST /api/backup?dryRun=1',
      'POST /api/backup?dryRun=1', h.fetchCalls[0] ? `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}` : 'NONE');
    checkEq('[UX-QW-03] 0 mutating POST /api/backup calls before user confirms modal',
      0, h.fetchCalls.filter(c => c.url === '/api/backup').length);
    const previewModalTxt = h.$('modalBody').textContent;
    check('[UX-QW-03] backup confirm modal displays field-level Было → Станет diffs',
      previewModalTxt.includes('Режим главного экрана') &&
      previewModalTxt.includes('Док → Сетка') &&
      previewModalTxt.includes('22% → 50%'), previewModalTxt);
    check('[UX-QW-03] backup confirm modal displays localized dry-run warnings & never leaks PIN',
      previewModalTxt.includes('MAC-адрес ПК (WoL)') && !previewModalTxt.includes('739104'), previewModalTxt);
    await h.createdElements.filter(e => e.id === 'backupCancelBtn').pop().click();

    // 2. Rollback confirmation modal displays pre-import undo summary + savedAtMs timestamp
    await h.$('rollbackBackupBtn').click();
    await h.flushMicrotasks();
    const rbModalTxt = h.$('modalBody').textContent;
    check('[UX-QW-03] rollback modal displays pre-import undo summary',
      rbModalTxt.includes('Экран: Док · Обои: Встроенные фото · Избранных: 3'), rbModalTxt);
    check('[UX-QW-03] rollback modal displays formatted savedAtMs timestamp (2026)',
      rbModalTxt.includes('2026'), rbModalTxt);
  },

  async 'UX-QW-04'({ html, scriptSrc, check }) {
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ backupUndoAvailable: true, hasBackupUndo: true }));
        if (c.url === '/api/backup/rollback') return makeJsonResponse(503, { ok: false, error: 'storage_write_failed' });
        if (c.url === '/api/backup' && c.method === 'POST') {
          return makeJsonResponse(200, {
            ok: true,
            changed: true,
            warnings: ['appearance.wallpaperIntervalMin', 'night.useSunSchedule', 'wol.broadcastIp']
          });
        }
        if (c.url === '/api/config') return makeJsonResponse(400, { ok: false, error: 'invalid_mac' });
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();

    // 1. storage_write_failed on /api/backup/rollback shows dedicated Russian rollback storage error (NOT wallpaper error!)
    await h.$('rollbackBackupBtn').click();
    await h.createdElements.filter(e => e.id === 'rollbackConfirmBtn').pop().click();
    await h.flushMicrotasks();
    const rbErrToast = h.$('toast').textContent;
    check('[UX-QW-04] /api/backup/rollback storage_write_failed shows rollback storage error (not обои)',
      rbErrToast.includes('откаченные настройки') && !rbErrToast.includes('обои'), rbErrToast);

    // 2. All 8 backup section keys & warning dot-paths map to human-readable Russian labels
    const all8Json = JSON.stringify({
      schemaVersion: 3,
      appearance: { homeMode: 'DOCK' },
      layout: { pinnedPackages: [] },
      night: { mode: 'AUTO' },
      sleep: { hdmiOff: true },
      weather: { cityName: '', latitude: null, longitude: null },
      bootAutoLaunch: { enabled: false, packageName: '' },
      wol: { name: 'PC', mac: '', broadcastIp: '255.255.255.255' },
      webRemote: { enabled: true, port: 8765 }
    });
    h.$('backupFile').files = [{ name: 'all8.json', size: all8Json.length, async text() { return all8Json; } }];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();
    const secTxt = h.$('modalBody').textContent;
    for (const ruSec of ['Оформление', 'Приложения и док', 'Ночной режим', 'Таймер сна', 'Погода', 'Автозапуск', 'Включение ПК (WoL)', 'LAN Web-пульт']) {
      check(`[UX-QW-04] backup preview localizes section '${ruSec}'`, secTxt.includes(ruSec), secTxt);
    }
    await h.createdElements.filter(e => e.id === 'backupConfirmBtn').pop().click();
    await h.flushMicrotasks();
    const warnToast = h.$('toast').textContent;
    check('[UX-QW-04] warning toast localizes dot-paths to Russian labels',
      warnToast.includes('Интервал смены обоев') &&
      warnToast.includes('Ночной режим по закату/рассвету') &&
      warnToast.includes('Широковещательный IP (WoL)'), warnToast);

    // 3. Localized 'unicast' / 'Uptime' / 'Disk' / 'Mbps' / 'TorrServe: ON-OFF' strings
    h.$('macIn').value = 'bad';
    await h.$('saveMacBtn').click();
    await h.flushMicrotasks();
    check('[UX-QW-04] invalid_mac localized without English "unicast"',
      h.$('toast').textContent.includes('одноадресный') && !h.$('toast').textContent.includes('unicast'), h.$('toast').textContent);
    check('[UX-QW-04] telemetry uses Мбит/с, Диск, Аптайм, TorrServe: ВКЛ (zero raw Mbps/Disk/Uptime/TorrServe: ON)',
      h.$('telNet').textContent.includes('Мбит/с') &&
      h.$('telHw').textContent.includes('Диск ') &&
      h.$('telHw').textContent.includes('Аптайм ') &&
      h.$('telHw').textContent.includes('TorrServe: ВКЛ') &&
      !/\b(?:unicast|Uptime|Mbps)\b|TorrServe:\s*O(?:N|FF)\b/.test(html));

    // 4. PascalCase Java exception simpleNames (ForegroundServiceStartNotAllowedException, BindException) & raw ASCII/prototype dryRun keys never leak raw English
    const hEx = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
        if (c.url === '/api/config') return makeJsonResponse(500, { ok: false, error: 'ForegroundServiceStartNotAllowedException', message: 'BindException' });
        if (c.url === '/api/backup?dryRun=1') {
          return makeJsonResponse(200, {
            ok: true,
            changes: [
              { key: '__proto__', before: 'x', after: 'y' },
              { key: 'constructor', before: 'a', after: 'b' },
              { key: 'appearance.futureSettingKey', before: '1', after: '2' }
            ],
            warnings: ['toString', 'hasOwnProperty', 'night.unknownAsciiFlag']
          });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await hEx.flushMicrotasks();
    hEx.$('macIn').value = '11:22:33:44:55:66';
    await hEx.$('saveMacBtn').click();
    await hEx.flushMicrotasks();
    const exToast = hEx.$('toast').textContent;
    check('[UX-QW-04] PascalCase Java exception names fall back to Russian toast instead of leaking raw',
      !exToast.includes('ForegroundServiceStartNotAllowedException') && !exToast.includes('BindException') && /[А-Яа-яЁё]/.test(exToast), exToast);

    hEx.$('backupFile').files = [{ name: 'p.json', size: all8Json.length, async text() { return all8Json; } }];
    hEx.$('backupFile').dispatchEvent({ type: 'change', target: hEx.$('backupFile') });
    await hEx.flushMicrotasks();
    const dryModalTxt = hEx.$('modalBody').textContent;
    check('[UX-QW-04] dryRun preview strips __proto__/constructor/toString/hasOwnProperty and localizes unknown ASCII dot-paths',
      !dryModalTxt.includes('__proto__') &&
      !dryModalTxt.includes('constructor') &&
      !dryModalTxt.includes('toString') &&
      !dryModalTxt.includes('hasOwnProperty') &&
      !dryModalTxt.includes('futureSettingKey') &&
      !dryModalTxt.includes('unknownAsciiFlag'), dryModalTxt);
  },

  async 'FEAT-QW-01'({ html, scriptSrc, check, checkEq }) {
    const css = extractCssBlock(html);
    check('[FEAT-QW-01] .fav-chip enforces >= 44px (2.75rem) touch target & horizontal scroll row',
      /\.fav-chip\{[^}]*min-block-size:2\.75rem/.test(css) && /\.fav-strip-row\{[^}]*overflow-x:auto/.test(css));

    let curApps = Array.from({ length: 10 }, (_, i) => ({
      package: `org.tv.fav${i}`,
      label: `Fav ${i}`,
      virtual: false,
      pinned: i < 9
    }));
    let launchErr = '';
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          return makeJsonResponse(200, sampleValidStatus({
            apps: curApps,
            layout: { dockOrder: curApps.map(a => a.package), pinned: curApps.filter(a => a.pinned).map(a => a.package), hidden: [] }
          }));
        }
        if (c.url === '/api/launch') {
          if (launchErr) return makeJsonResponse(400, { ok: false, error: launchErr });
          return makeJsonResponse(200, { ok: true, result: 'launched' });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();

    const strip = h.$('favStrip');
    check('[FEAT-QW-01] #favStrip mounted directly under #nowPlayingBar and visible when apps are pinned',
      !!(strip && !strip.classList.contains('hidden') && h.$('nowPlayingBar').nextSibling === strip));
    const chips = [];
    const collectBtns = node => {
      if (!node || !node.children) return;
      for (const c of node.children) { if (c.tagName === 'BUTTON') chips.push(c); collectBtns(c); }
    };
    collectBtns(strip);
    checkEq('[FEAT-QW-01] #favStrip caps at 8 pinned apps in Dock order + 1 "Все →" jump chip (9 total)', 9, chips.length);
    check('[FEAT-QW-01] first chip is Fav 0 and last chip is Все →',
      !!(chips[0] && chips[0].textContent.includes('Fav 0') && chips[8] && chips[8].textContent.includes('Все →')));

    h.fetchCalls.length = 0;
    if (chips[0]) await chips[0].click();
    await h.flushMicrotasks();
    checkEq('[FEAT-QW-01] tapping favorite pill calls POST /api/launch with exact package',
      JSON.stringify({ package: 'org.tv.fav0' }), h.fetchCalls[0] && h.fetchCalls[0].body);

    launchErr = 'bal_blocked_not_default_home';
    if (chips[1]) await chips[1].click();
    await h.flushMicrotasks();
    check('[FEAT-QW-01] respects BAL warning feedback on unrooted/non-home devices',
      h.$('toast').textContent.includes('главным экраном'), h.$('toast').textContent);

    // 0 pinned apps -> hides #favStrip cleanly
    curApps = curApps.map(a => Object.assign({}, a, { pinned: false }));
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    check('[FEAT-QW-01] #favStrip hides cleanly when 0 apps are pinned', !!(strip && strip.classList.contains('hidden')));
  },

  async 'FEAT-QW-02'({ html, scriptSrc, check, checkEq }) {
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          return makeJsonResponse(200, sampleValidStatus({
            wallpaperIntervalMin: 120,
            dimPercent: 35,
            nightDimPercent: 68,
            ambientTimeoutMin: 30,
            dockPinnedOnly: true,
            showClock: false
          }));
        }
        return makeJsonResponse(200, { ok: true, message: 'config_saved' });
      }
    });
    await h.flushMicrotasks();

    for (const id of ['wpIntervalSel', 'dimPercentSel', 'nightDimSel', 'ambientTimeoutSel', 'dockPinnedOnlyChk', 'showClockChk', 'wpRefreshDailyBtn', 'oledBlackoutBtn']) {
      check(`[FEAT-QW-02] #${id} control present`, !!h.$(id));
    }
    checkEq('[FEAT-QW-02] syncs wallpaperIntervalMin=120 (2h)', '120', h.$('wpIntervalSel') && h.$('wpIntervalSel').value);
    checkEq('[FEAT-QW-02] syncs dimPercent=35', '35', h.$('dimPercentSel') && h.$('dimPercentSel').value);
    checkEq('[FEAT-QW-02] syncs nightDimPercent=68', '68', h.$('nightDimSel') && h.$('nightDimSel').value);
    checkEq('[FEAT-QW-02] syncs ambientTimeoutMin=30', '30', h.$('ambientTimeoutSel') && h.$('ambientTimeoutSel').value);
    checkEq('[FEAT-QW-02] syncs dockPinnedOnly=true', true, !!(h.$('dockPinnedOnlyChk') && h.$('dockPinnedOnlyChk').checked));
    checkEq('[FEAT-QW-02] syncs showClock=false', false, !!(h.$('showClockChk') && h.$('showClockChk').checked));

    // Verify extended schedules (1m-60m ambient, 1m..1440m=24h wallpaper) & 30-82% nightDim presets exist
    const wpVals = h.$('wpIntervalSel') ? Array.from(h.$('wpIntervalSel').children).map(o => o.value) : [];
    for (const v of ['0', '1', '2', '15', '60', '120', '240', '360', '720', '1440']) {
      check(`[FEAT-QW-02] #wpIntervalSel includes ${v}m`, wpVals.includes(v));
    }
    const ambVals = h.$('ambientTimeoutSel') ? Array.from(h.$('ambientTimeoutSel').children).map(o => o.value) : [];
    for (const v of ['0', '1', '2', '3', '5', '10', '15', '30', '60']) {
      check(`[FEAT-QW-02] #ambientTimeoutSel includes ${v}m`, ambVals.includes(v));
    }
    const ndVals = h.$('nightDimSel') ? Array.from(h.$('nightDimSel').children).map(o => o.value) : [];
    for (const v of ['30', '40', '50', '55', '68', '82']) {
      check(`[FEAT-QW-02] #nightDimSel includes ${v}%`, ndVals.includes(v));
    }

    h.fetchCalls.length = 0;
    if (h.$('wpIntervalSel')) { h.$('wpIntervalSel').value = '1440'; h.$('wpIntervalSel').dispatchEvent({ type: 'change', target: h.$('wpIntervalSel') }); }
    if (h.$('dimPercentSel')) { h.$('dimPercentSel').value = '50'; h.$('dimPercentSel').dispatchEvent({ type: 'change', target: h.$('dimPercentSel') }); }
    if (h.$('nightDimSel')) { h.$('nightDimSel').value = '82'; h.$('nightDimSel').dispatchEvent({ type: 'change', target: h.$('nightDimSel') }); }
    if (h.$('ambientTimeoutSel')) { h.$('ambientTimeoutSel').value = '60'; h.$('ambientTimeoutSel').dispatchEvent({ type: 'change', target: h.$('ambientTimeoutSel') }); }
    if (h.$('dockPinnedOnlyChk')) { h.$('dockPinnedOnlyChk').checked = false; h.$('dockPinnedOnlyChk').dispatchEvent({ type: 'change', target: h.$('dockPinnedOnlyChk') }); }
    if (h.$('showClockChk')) { h.$('showClockChk').checked = true; h.$('showClockChk').dispatchEvent({ type: 'change', target: h.$('showClockChk') }); }
    if (h.$('wpRefreshDailyBtn')) await h.$('wpRefreshDailyBtn').click();
    if (h.$('oledBlackoutBtn')) await h.$('oledBlackoutBtn').click();
    await h.flushMicrotasks();

    const cfgBodies = h.fetchCalls.filter(c => c.url === '/api/config').map(c => JSON.parse(c.body));
    check('[FEAT-QW-02] dispatches all 6 appearance/night config fields cleanly',
      cfgBodies.some(b => b.wallpaperIntervalMin === 1440) &&
      cfgBodies.some(b => b.dimPercent === 50) &&
      cfgBodies.some(b => b.nightDimPercent === 82) &&
      cfgBodies.some(b => b.ambientTimeoutMin === 60) &&
      cfgBodies.some(b => b.dockPinnedOnly === false) &&
      cfgBodies.some(b => b.showClock === true), JSON.stringify(cfgBodies));
    const actBodies = h.fetchCalls.filter(c => c.url === '/api/action').map(c => JSON.parse(c.body));
    check('[FEAT-QW-02] #wpRefreshDailyBtn and #oledBlackoutBtn dispatch daily refresh and True OLED Audio Blackout',
      actBodies.some(b => b.action === 'refresh_daily_wallpaper') &&
      actBodies.some(b => b.action === 'audio_blackout' && b.trueBlack === true), JSON.stringify(actBodies));
  },

  async 'FEAT-QW-03'({ html, scriptSrc, check, checkEq }) {
    const h = createHarness(html, scriptSrc, {
      location: { origin: 'http://192.168.50.88:8765', port: '8765' },
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ volume: { level: 5, max: 15, muted: false } }));
        if (c.url === '/api/action') {
          const b = JSON.parse(c.body || '{}');
          if (b.action === 'volume_set' && typeof b.percent === 'number') {
            const lvl = Math.round((b.percent / 100) * 15);
            return makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: lvl, max: 15, muted: false } } });
          }
        }
        return makeJsonResponse(200, { ok: true, result: 'volume_updated' });
      }
    });
    await h.flushMicrotasks();

    // 1. Live-IP (location.origin) prefilled snippets with volume percent & masked <PIN> placeholder
    for (const id of ['snipCurl', 'snipHa', 'snipMd']) {
      const txt = h.$(id) ? h.$(id).textContent : '';
      check(`[FEAT-QW-03] #${id} prefills live location.origin http://192.168.50.88:8765`, txt.includes('http://192.168.50.88:8765'), txt);
      check(`[FEAT-QW-03] #${id} includes volume_set percent example`, txt.includes('"percent"'), txt);
      check(`[FEAT-QW-03] #${id} keeps <PIN> masked and NEVER leaks active PIN 739104`, txt.includes('<PIN>') && !txt.includes('739104'), txt);
    }

    // 2. Volume percent preset chip & numeric input (0..100) -> POST /api/action {action:'volume_set', percent}
    const pct25 = h.allElements.find(e => e.dataset && e.dataset.volPct === '25');
    check('[FEAT-QW-03] volume percent preset chip [data-vol-pct="25"] & #volPctIn/#volPctBtn exist',
      !!(pct25 && h.$('volPctIn') && h.$('volPctBtn')));

    h.fetchCalls.length = 0;
    if (pct25) await pct25.click();
    await h.flushMicrotasks();
    checkEq('[FEAT-QW-03] 25% chip dispatches POST /api/action {"action":"volume_set","percent":25}',
      JSON.stringify({ action: 'volume_set', percent: 25 }), h.fetchCalls[0] && h.fetchCalls[0].body);

    h.fetchCalls.length = 0;
    if (h.$('volPctIn')) h.$('volPctIn').value = '80';
    if (h.$('volPctBtn')) await h.$('volPctBtn').click();
    await h.flushMicrotasks();
    checkEq('[FEAT-QW-03] #volPctIn=80 dispatches POST /api/action {"action":"volume_set","percent":80}',
      JSON.stringify({ action: 'volume_set', percent: 80 }), h.fetchCalls[0] && h.fetchCalls[0].body);
    checkEq('[FEAT-QW-03] #volVal updates to mapped 12/15', '12/15', h.$('volVal').textContent);

    // 3. Out-of-range / non-numeric percent rejected cleanly with 0 fetches
    h.fetchCalls.length = 0;
    for (const bad of ['-5', '101', 'abc', '']) {
      if (h.$('volPctIn')) h.$('volPctIn').value = bad;
      if (h.$('volPctBtn')) await h.$('volPctBtn').click();
      await h.flushMicrotasks();
    }
    checkEq('[FEAT-QW-03] out-of-range/non-numeric percent sends 0 fetches', 0, h.fetchCalls.length);
    check('[FEAT-QW-03] invalid percent shows error toast', h.$('toast').classList.contains('is-err'));

    // 4. Out-of-order sendVolumePercent completion (25% delayed vs 75% fast) never clobbers newer 75% UI state
    let d25 = null;
    const hRace = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ volume: { level: 5, max: 15, muted: false } }));
        if (c.url === '/api/action') {
          const b = JSON.parse(c.body || '{}');
          if (b.percent === 25) { d25 = deferred(); return await d25.promise; }
          if (b.percent === 75) return makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: 11, max: 15, muted: false } } });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await hRace.flushMicrotasks();
    const chip25 = hRace.allElements.find(e => e.dataset && e.dataset.volPct === '25');
    const chip75 = hRace.allElements.find(e => e.dataset && e.dataset.volPct === '75');
    const p25 = chip25.click();
    await hRace.flushMicrotasks();
    await chip75.click();
    await hRace.flushMicrotasks();
    checkEq('[FEAT-QW-03] newer 75% updates #volVal to 11/15', '11/15', hRace.$('volVal').textContent);
    d25.resolve(makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: 4, max: 15, muted: false } } }));
    await p25;
    await hRace.flushMicrotasks();
    checkEq('[FEAT-QW-03] stale late 25% response never clobbers #volVal from 11/15 back to 4/15', '11/15', hRace.$('volVal').textContent);
    checkEq('[FEAT-QW-03] stale late 25% response never clobbers #volSlider from 11 back to 4', '11', hRace.$('volSlider').value);
  },

  async 'FEAT-QW-04'({ html, scriptSrc, check, checkEq }) {
    const h = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          return makeJsonResponse(200, sampleValidStatus({
            nightMode: 'AUTO',
            useSunSchedule: true,
            nightLabel: 'Авто (По солнцу 16:05–08:47)'
          }));
        }
        return makeJsonResponse(200, { ok: true, message: 'config_saved' });
      }
    });
    await h.flushMicrotasks();

    const chk = h.$('nightSunChk');
    const st = h.$('nightSunStatus');
    check('[FEAT-QW-04] #nightSunChk ("По закату / рассвету") and #nightSunStatus exist', !!(chk && st));
    checkEq('[FEAT-QW-04] #nightSunChk syncs useSunSchedule=true from /api/status', true, !!(chk && chk.checked));
    check('[FEAT-QW-04] #nightSunStatus displays live solar schedule status',
      !!(st && st.textContent.includes('По солнцу 16:05–08:47')), st ? st.textContent : '');

    h.fetchCalls.length = 0;
    if (chk) {
      chk.checked = false;
      chk.dispatchEvent({ type: 'change', target: chk });
    }
    await h.flushMicrotasks();
    checkEq('[FEAT-QW-04] toggling #nightSunChk off sends POST /api/config {"useSunSchedule":false}',
      JSON.stringify({ useSunSchedule: false }), h.fetchCalls[0] && h.fetchCalls[0].body);

    h.fetchCalls.length = 0;
    if (chk) {
      chk.checked = true;
      chk.dispatchEvent({ type: 'change', target: chk });
    }
    await h.flushMicrotasks();
    checkEq('[FEAT-QW-04] toggling #nightSunChk on sends POST /api/config {"useSunSchedule":true} with 0 extra external HTTP fetches',
      1, h.fetchCalls.length);
  }
};

async function runLane3Suite(ctx) {
  for (const id of Object.keys(LANE3_CASES)) {
    await LANE3_CASES[id](ctx);
  }
}

async function runAllTests() {
  const tracker = createTracker();
  const check = tracker.check.bind(tracker);
  const checkEq = tracker.checkEq.bind(tracker);
  const { rawBytes, html, scripts } = loadWebRemoteHtml();
  const argv = process.argv.slice(2);
  const lane3Id = parseArgValue(argv, '--lane3=');
  const cc7Filter = parseArgValue(argv, '--cc7=') || String(process.env.CC7_FILTER || '').trim();
  const onlyId = parseArgValue(argv, '--only=');

  if (lane3Id) {
    const fn = Object.prototype.hasOwnProperty.call(LANE3_CASES, lane3Id) ? LANE3_CASES[lane3Id] : null;
    if (!fn) {
      console.error(`Unknown --lane3 case: ${lane3Id}`);
      process.exit(2);
    }
    await fn({ html, scriptSrc: scripts[0] || '', check, checkEq });
    const selfFile = path.join(TEST_ROOT_DIR, 'web_remote_test.mjs');
    const selfSha = crypto.createHash('sha256').update(fs.readFileSync(selfFile)).digest('hex');
    console.log(`TEST_FILE=launcher/test/web_remote_test.mjs TEST_FILE_SHA256=${selfSha}`);
    const { passed, failed } = tracker.summary();
    console.log(`web_remote_test.mjs[lane3:${lane3Id}]: passed=${passed} failed=${failed}`);
    if (failed > 0 || passed === 0) process.exit(1);
    return;
  }

  if (cc7Filter) {
    const ctx = { html, scriptSrc: scripts[0] || '', check, checkEq };
    const ran = await runCc741dOnlyCase(cc7Filter, ctx);
    if (!ran) {
      console.error(`Unknown CC7_FILTER/--cc7 case: ${cc7Filter}`);
      process.exit(2);
    }
    const suiteRel = 'launcher/test/web_remote/suite_cc7_41d.mjs';
    const specFile = path.join(TEST_ROOT_DIR, 'web_remote', 'suite_cc7_41d.mjs');
    const specSha = crypto.createHash('sha256').update(fs.readFileSync(specFile)).digest('hex');
    console.log(`TEST_FILE=${suiteRel} TEST_FILE_SHA256=${specSha}`);
    const { passed, failed } = tracker.summary();
    console.log(`web_remote_test.mjs[cc7:${cc7Filter}]: passed=${passed} failed=${failed}`);
    if (failed > 0 || passed === 0) process.exit(1);
    return;
  }

  if (onlyId) {
    const ctx = { html, scriptSrc: scripts[0] || '', check, checkEq };
    let ran = await runWave42c1OnlyCase(onlyId, ctx);
    let suiteRel = 'launcher/test/web_remote/suite_wave42c_specs.mjs';
    if (!ran) {
      ran = await runWave42c2OnlyCase(onlyId, ctx);
      suiteRel = 'launcher/test/web_remote/suite_wave42c2_a11y_qw.mjs';
    }
    if (!ran) {
      ran = await runCc741dOnlyCase(onlyId, ctx);
      suiteRel = 'launcher/test/web_remote/suite_cc7_41d.mjs';
    }
    if (!ran) {
      console.error(`Unknown --only case: ${onlyId}`);
      process.exit(2);
    }
    const specFile = path.join(TEST_ROOT_DIR, 'web_remote', path.basename(suiteRel));
    const specSha = crypto.createHash('sha256').update(fs.readFileSync(specFile)).digest('hex');
    console.log(`TEST_FILE=${suiteRel} TEST_FILE_SHA256=${specSha}`);
    const { passed, failed } = tracker.summary();
    console.log(`web_remote_test.mjs[${onlyId}]: passed=${passed} failed=${failed}`);
    if (failed > 0 || passed === 0) process.exit(1);
    return;
  }

  const { scriptSrc } = await runSecurityAuthControlsSuite({ rawBytes, html, check, checkEq });
  await runFeaturesV32Suite({ html, scriptSrc, check, checkEq });
  await runWave42cSpecsSuite({ html, scriptSrc, check, checkEq });
  await runWave42c2A11yQwSuite({ html, scriptSrc, check, checkEq });
  await runCc741dSuite({ html, scriptSrc, check, checkEq });
  await runLane3Suite({ html, scriptSrc, check, checkEq });

  const { passed, failed } = tracker.summary();
  console.log(`web_remote_test.mjs: passed=${passed} failed=${failed}`);
  if (failed > 0) process.exit(1);
}

runAllTests().catch(err => {
  console.error('FATAL in web_remote_test.mjs:', err);
  process.exit(1);
});
