import fs from 'node:fs';
import path from 'node:path';
import {
  TEST_ROOT_DIR,
  createHarness,
  deferred,
  makeJsonResponse,
  padBytes,
  sampleValidStatus,
  walkTree
} from './web_remote_harness.mjs';

export async function runWave42cSpecsSuite({ html, scriptSrc, check, checkEq }) {
  const styleMatch = html.match(/<style>([\s\S]*?)<\/style>/);
  const cssSrc = styleMatch ? styleMatch[1] : '';

  // === 11a. [TEST-017][TEST-018][TEST-019][TEST-021][ARCH-007] Harness Fidelity & Deslop ===
  {
    const dirEntries = fs.readdirSync(TEST_ROOT_DIR);
    check('[ARCH-007] launcher/test/ stays <= 15 entries (no wide-directory)', dirEntries.length <= 15, `entries=${dirEntries.length}`);
    const mjsFiles = [
      path.join(TEST_ROOT_DIR, 'web_remote_test.mjs'),
      ...fs.readdirSync(path.join(TEST_ROOT_DIR, 'web_remote'))
        .filter(f => f.endsWith('.mjs'))
        .map(f => path.join(TEST_ROOT_DIR, 'web_remote', f))
    ];
    for (const fp of mjsFiles) {
      const content = fs.readFileSync(fp, 'utf8');
      const lineCount = content.split('\n').length;
      check(`[ARCH-007] ${path.basename(fp)} <= 1500 lines`, lineCount <= 1500, `lines=${lineCount}`);
      check(`[ARCH-007] ${path.basename(fp)} UTF-8 LF only`, !content.includes('\r\n'));
    }

    const h = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
    });
    await h.flushMicrotasks();

    // TEST-017 & TEST-021: constructible URL + non-Array HTMLCollection
    checkEq('[TEST-017][TEST-021] sandbox URL is constructible function', 'function', typeof h.sandbox.URL);
    const parsedUrl = new h.sandbox.URL('https://example.com/a?x=1');
    checkEq('[TEST-017] new URL() parses hostname natively', 'example.com', parsedUrl.hostname);
    checkEq('[TEST-021] FakeElement.children is non-Array HTMLCollection', false, Array.isArray(h.$('appsBox').children));

    // TEST-018: timers.fireAll() skips timers cancelled during same pass; FakeElement.click() runs addEventListener
    let secondFired = false;
    let t2Id = null;
    h.timers.setTimeout(() => { h.timers.clearTimeout(t2Id); }, 111);
    t2Id = h.timers.setTimeout(() => { secondFired = true; }, 111);
    h.timers.fireAll(t => t.ms === 111);
    checkEq('[TEST-018] timers.fireAll() skips already-cancelled timer', false, secondFired);

    let listenerClicks = 0;
    const probeBtn = h.document.createElement('button');
    probeBtn.addEventListener('click', () => { listenerClicks++; });
    await probeBtn.click();
    checkEq('[TEST-018][TEST-019] FakeElement.click() dispatches addEventListener click', 1, listenerClicks);
    checkEq('[TEST-018][TEST-019] detached created element has isConnected=false', false, probeBtn.isConnected);
    const staticKeyBtn = h.allElements.find(e => e.dataset.key === '19');
    checkEq('[TEST-019] static id-less key button is connected to document tree', true, !!(staticKeyBtn && staticKeyBtn.isConnected));
  }

  // === 11b. [BUG-114][BUG-123][BUG-131][BUG-142][BUG-144][PROTO-033][PROTO-034][PROTO-035][PROTO-041] Auth & Retry-After ===
  {
    // BUG-131: #rememberPin appears before #pinInput in #loginCard
    const loginStart = html.indexOf('id="loginCard"');
    const remIdx = html.indexOf('id="rememberPin"', loginStart);
    const pinInIdx = html.indexOf('id="pinInput"', loginStart);
    check('[BUG-131] #rememberPin placed above #pinInput in #loginCard', remIdx > loginStart && pinInIdx > remIdx);

    // BUG-114 & BUG-123: 401 records lastFailedPin blocking duplicate auto-submit; transient error does NOT blacklist valid PIN or wipe remembered localStorage
    let authMode = '401', retryAfterHdr = '30';
    const h = createHarness(html, scriptSrc, {
      fetchHandler: async () => {
        if (authMode === '401') return makeJsonResponse(401, { ok: false, error: 'unauthorized' });
        if (authMode === '429') return makeJsonResponse(429, { ok: false, error: 'rate_limited' }, { 'Retry-After': retryAfterHdr });
        if (authMode === '403') return makeJsonResponse(403, { ok: false, error: 'forbidden' });
        if (authMode === 'offline') throw new TypeError('Failed to fetch');
        return makeJsonResponse(200, sampleValidStatus());
      }
    });
    h.$('pinInput').value = '111111'; await h.$('pinBtn').click(); await h.flushMicrotasks();
    h.fetchCalls.length = 0;
    h.$('pinInput').value = '111111'; h.$('pinInput').dispatchEvent({ type: 'input', target: h.$('pinInput') });
    h.timers.fireAll(t => t.ms === 250); await h.flushMicrotasks();
    checkEq('[BUG-114][BUG-123] HTTP 401 records lastFailedPin & blocks duplicate auto-submit', 0, h.fetchCalls.length);
    authMode = 'offline'; h.$('pinInput').value = '739104'; await h.$('pinBtn').click(); await h.flushMicrotasks();
    authMode = 'ok'; h.fetchCalls.length = 0;
    h.$('pinInput').value = '739104'; h.$('pinInput').dispatchEvent({ type: 'input', target: h.$('pinInput') });
    h.timers.fireAll(t => t.ms === 250); await h.flushMicrotasks();
    check('[BUG-114][BUG-123] transient offline error does not blacklist valid PIN', h.fetchCalls.length === 1 && !h.$('appWrap').classList.contains('hidden'));
    checkEq('[BUG-142] successful PIN login focuses #refreshBtn', h.$('refreshBtn'), h.document.activeElement);
    await h.$('logoutBtn').click();
    authMode = '429'; retryAfterHdr = '30'; h.$('pinInput').value = '222222'; await h.$('pinBtn').click(); await h.flushMicrotasks();
    check('[PROTO-033][PROTO-034][PROTO-035][PROTO-041][BUG-144] 429 honors Retry-After: 30', h.$('loginErr').textContent.includes('30 секунд'), h.$('loginErr').textContent);
    h.fetchCalls.length = 0;
    checkEq('[PROTO-011] #pinBtn disabled during active 30s 429 lockout', true, h.$('pinBtn').disabled);
    await h.$('pinBtn').click(); await h.flushMicrotasks();
    checkEq('[PROTO-011] clicking gated #pinBtn during 429 lockout sends 0 fetches', 0, h.fetchCalls.length);
    for (let i = 0; i < 31 && h.$('pinBtn').disabled; i++) h.timers.fireAll(t => t.ms === 1000);
    authMode = '403'; await h.$('pinBtn').click(); await h.flushMicrotasks();
    const err403 = h.$('loginErr').textContent;
    h.timers.fireAll(t => t.ms === 1000);
    checkEq('[BUG-144] non-429 login error keeps 403 text after lockTimer cleared', err403, h.$('loginErr').textContent);
    authMode = '429'; retryAfterHdr = '2'; await h.$('pinBtn').click(); await h.flushMicrotasks();
    check('[BUG-144][PROTO-035] pluralization 2 секунды', h.$('loginErr').textContent.includes('2 секунды'), h.$('loginErr').textContent);
    h.timers.fireAll(t => t.ms === 1000);
    check('[BUG-144][PROTO-035] pluralization 1 секунду', h.$('loginErr').textContent.includes('1 секунду'), h.$('loginErr').textContent);
    h.timers.fireAll(t => t.ms === 1000);
    checkEq('[BUG-144][PROTO-035] countdown clears #loginErr cleanly at 0', '', h.$('loginErr').textContent);
    let coldMode = 'offline';
    const hCold = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async () => coldMode === 'offline' ? Promise.reject(new TypeError('Failed to fetch')) : makeJsonResponse(200, sampleValidStatus())
    });
    await hCold.flushMicrotasks();
    checkEq('[BUG-123] cold start with remembered PIN initializes #rememberPin checked', true, hCold.$('rememberPin').checked);
    checkEq('[BUG-123] cold start transient offline keeps localStorage PIN', '739104', hCold.lsBacking.get('ambient_home_pin_v3'));
    coldMode = 'ok'; await hCold.$('pinBtn').click(); await hCold.flushMicrotasks();
    checkEq('[BUG-123] cold start retry login keeps remembered localStorage PIN', '739104', hCold.lsBacking.get('ambient_home_pin_v3'));
  }

  // === 11c. [BUG-115][BUG-117][BUG-120][BUG-125][PROTO-032][UX-001] Bridge Transitions, Lite Ordering & Offline Banner ===
  {
    let statusResp = sampleValidStatus({ bridgeAvailable: true, nightLabel: 'Авто (22:00–07:00)', sleepActive: false, sleepBadge: '' });
    let liteHandler = async () => makeJsonResponse(200, { ok: true, bridgeAvailable: false, nightLabel: 'Вкл (ручной)', sleepActive: true, sleepBadge: '15м' });
    let failFull = false;
    const h = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status?scope=lite') return await liteHandler(call);
        if (call.url === '/api/status') { if (failFull) throw new TypeError('Failed to fetch'); return makeJsonResponse(200, statusResp); }
        if (call.url === '/api/action') return makeJsonResponse(200, { ok: true, result: 'night_updated', state: { nightActive: true, nightMode: 'ON', nightLabel: 'Вкл (ручной)', sleepActive: true, sleepBadge: '45м' } });
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();
    check('[UX-001] #offlineBanner exists & hidden when online', !!(h.$('offlineBanner') && h.$('offlineBanner').classList.contains('hidden')));
    await h.$('nightBtn').click(); await h.flushMicrotasks();
    check('[PROTO-032][BUG-125] actionStateSlice updates #telMeta nightLabel & sleepBadge preserving weather',
      h.$('telMeta').textContent.includes('Вкл (ручной)') && h.$('telMeta').textContent.includes('45м') && h.$('telMeta').textContent.includes('Казань'), h.$('telMeta').textContent);
    h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    check('[BUG-115][BUG-125] lite bridge true->false removes .kill from #appsBox',
      Array.from(h.$('appsBox').children).every(w => !Array.from(w.children).some(c => c.classList.contains('kill'))));
    check('[BUG-115] lite bridge true->false hides AFR & USB rows', h.$('afrRow').classList.contains('hidden') && h.$('usbRow').classList.contains('hidden'));
    h.fetchCalls.length = 0; statusResp = sampleValidStatus({ bridgeAvailable: true });
    liteHandler = async () => makeJsonResponse(200, { ok: true, bridgeAvailable: true });
    h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    check('[BUG-115] lite bridge false->true triggers full /api/status refresh', h.fetchCalls.some(c => c.url === '/api/status'));
    check('[BUG-115] full refresh restores AFR, USB & .kill buttons',
      !h.$('afrRow').classList.contains('hidden') && !h.$('usbRow').classList.contains('hidden') &&
      Array.from(h.$('appsBox').children[0].children).some(c => c.classList.contains('kill')));
    const slowLite = deferred(); let liteCalls = 0;
    liteHandler = async () => { liteCalls++; return await slowLite.promise; };
    h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    checkEq('[BUG-120] concurrent loadStatusLite coalesced to 1 in-flight request', 1, liteCalls);
    statusResp = sampleValidStatus({ bridgeAvailable: true, volume: { level: 14, max: 15, muted: false } });
    await h.$('refreshBtn').click(); await h.flushMicrotasks();
    checkEq('[BUG-120] fresh full status sets volume 14/15', '14/15', h.$('volVal').textContent);
    slowLite.resolve(makeJsonResponse(200, { ok: true, volume: { level: 2, max: 15, muted: false } })); await h.flushMicrotasks();
    checkEq('[BUG-120] stale lite response discarded by latestStatusSeq', '14/15', h.$('volVal').textContent);
    liteHandler = async () => { throw new TypeError('Failed to fetch'); };
    h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    check('[BUG-117][UX-001] lite disconnect reveals #offlineBanner', !!(h.$('offlineBanner') && !h.$('offlineBanner').classList.contains('hidden')));
    checkEq('[BUG-117][UX-001] lite disconnect degrades #badge to Нет связи', 'Нет связи', h.$('badge').textContent);
    check('[UX-001] lite disconnect marks #telCard visually stale', h.$('telCard').classList.contains('tel-stale'));
    h.fetchCalls.length = 0; failFull = false;
    if (h.$('offlineRetryBtn')) {
      await h.$('offlineRetryBtn').click(); await h.flushMicrotasks();
      check('[UX-001] #offlineRetryBtn calls /api/status and clears #offlineBanner',
        h.fetchCalls.some(c => c.url === '/api/status') && h.$('offlineBanner').classList.contains('hidden') &&
        h.$('badge').textContent === 'Полное управление' && !h.$('telCard').classList.contains('tel-stale'));
    } else check('[UX-001] #offlineRetryBtn exists in DOM', false, 'missing #offlineRetryBtn');
    h.navigator.onLine = false; h.window.dispatchEvent({ type: 'offline' });
    check('[BUG-117][UX-001] window offline event shows #offlineBanner & Нет связи badge',
      !!(h.$('offlineBanner') && !h.$('offlineBanner').classList.contains('hidden') && h.$('badge').textContent === 'Нет связи'));
    h.fetchCalls.length = 0; h.navigator.onLine = true; h.window.dispatchEvent({ type: 'online' }); await h.flushMicrotasks();
    check('[BUG-117][UX-001] window online event auto-resyncs & restores badge',
      h.fetchCalls.some(c => c.url === '/api/status') && !!(h.$('offlineBanner') && h.$('offlineBanner').classList.contains('hidden')) && h.$('badge').textContent === 'Полное управление');
  }

  // === 11d. [BUG-116][BUG-122][BUG-130][BUG-121][BUG-148] Volume Rollback/Seq, Hold-Repeat, Touchpad & Keydown ===
  {
    let volFail = true;
    let pendingVol1 = null;
    let volCallIdx = 0;
    const h = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true, volume: { level: 9, max: 15, muted: false } }));
        if (call.url === '/api/action') {
          const body = JSON.parse(call.body);
          if (body.action === 'volume_set' || body.action === 'volume_step') {
            volCallIdx++;
            if (pendingVol1 === 'DEFER') {
              const d = deferred();
              pendingVol1 = d;
              return await d.promise;
            }
            if (volFail) throw new TypeError('Failed to fetch');
            const lvl = body.action === 'volume_set' ? body.level : 10;
            return makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: lvl, max: 15, muted: false } } });
          }
        }
        return makeJsonResponse(200, { ok: true, result: 'key_sent' });
      }
    });
    await h.flushMicrotasks();

    // BUG-116 / BUG-122 / BUG-130: failed volume_set rolls back slider & lastSentVol so retry is NOT dropped
    const setSl = (v, ev = 'change') => { h.$('volSlider').value = v; h.$('volSlider').dispatchEvent({ type: ev, target: h.$('volSlider') }); };
    setSl('13'); await h.flushMicrotasks();
    checkEq('[BUG-116][BUG-122][BUG-130] failed volume_set rolls back slider to 9', '9', String(h.$('volSlider').value));
    checkEq('[BUG-116][BUG-122] failed volume_set rolls back #volVal to 9/15', '9/15', h.$('volVal').textContent);
    volFail = false; h.fetchCalls.length = 0; setSl('13'); await h.flushMicrotasks();
    checkEq('[BUG-122] retry after rollback sends volume_set(13)', 1, h.fetchCalls.length);
    checkEq('[BUG-122] successful retry updates slider to 13/15', '13/15', h.$('volVal').textContent);
    volFail = true; setSl('4', 'input'); await h.$('volUpBtn').click(); await h.flushMicrotasks();
    checkEq('[BUG-116][BUG-122] stepVolume cancels pending 180ms volTimer', 0, h.timers.list().filter(t => t.ms === 180).length);
    checkEq('[BUG-116][BUG-130] failed stepVolume rolls back to lastConfirmedVol 13', '13', String(h.$('volSlider').value));
    pendingVol1 = 'DEFER'; volFail = false; setSl('5'); await h.flushMicrotasks();
    const slowVolDef = pendingVol1; pendingVol1 = null; setSl('11'); await h.flushMicrotasks();
    checkEq('[BUG-122] newer volume_set(11) wins', '11/15', h.$('volVal').textContent);
    slowVolDef.resolve(makeJsonResponse(503, { ok: false, error: 'service_unavailable' })); await h.flushMicrotasks();
    checkEq('[BUG-122] stale failed volume_set(5) does not overwrite confirmed 11', '11/15', h.$('volVal').textContent);
    const upBtn = h.allElements.find(e => e.dataset.key === '19');
    h.fetchCalls.length = 0; upBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
    h.timers.fireAll(t => t.ms === 420); await h.flushMicrotasks();
    upBtn.dispatchEvent({ type: 'pointerup', button: 0 }); await upBtn.click(); await h.flushMicrotasks();
    checkEq('[BUG-121][BUG-148] hold-repeat suppresses trailing click on pointerup (1 key, not 2)', 1, h.fetchCalls.length);
    const pad = h.$('touchpad'); h.fetchCalls.length = 0;
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 1 });
    pad.dispatchEvent({ type: 'pointerdown', clientX: 150, clientY: 50, button: 0, pointerId: 2 });
    pad.dispatchEvent({ type: 'pointerup', clientX: 150, clientY: 50, button: 0, pointerId: 2 }); await h.flushMicrotasks();
    checkEq('[BUG-148] touchpad ignores secondary pointerId up', 0, h.fetchCalls.length);
    h.window.dispatchEvent({ type: 'blur' });
    pad.dispatchEvent({ type: 'pointerup', clientX: 120, clientY: 50, button: 0, pointerId: 1 }); await h.flushMicrotasks();
    checkEq('[BUG-148] window blur resets padDown so stale pointerup fires 0 keys', 0, h.fetchCalls.length);
    await h.$('rebootBtn').click(); h.fetchCalls.length = 0;
    pad.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {}, stopPropagation() {} }); await h.flushMicrotasks();
    checkEq('[BUG-148] touchpad keydown bails out when modal is open', 0, h.fetchCalls.length);
    await h.createdElements.filter(e => e.id === 'rebootCancelBtn').pop().click();
    h.document.activeElement = h.document.body; h.fetchCalls.length = 0;
    h.document.dispatchEvent({ type: 'keydown', key: ' ', repeat: true, preventDefault() {} }); await h.flushMicrotasks();
    checkEq('[BUG-148] desktop keydown ignores repeated Space toggle flood', 0, h.fetchCalls.length);
  }

  // === 11e. [BUG-119][BUG-124][BUG-126][BUG-127][BUG-145][BUG-146][BUG-147] Focus, Races, Epoch, Modal Toast, Reboot, Sleep ===
  {
    const hDock = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => call.url === '/api/status' ? makeJsonResponse(200, sampleValidStatus())
        : (call.url === '/api/dock' ? makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' }) : makeJsonResponse(200, { ok: true }))
    });
    await hDock.flushMicrotasks(); await hDock.$('toggleDockEdit').click();
    const row0Pin = Array.from(hDock.$('dockEditor').children)[0].children[1];
    check('[BUG-119] dock button tagged with data-pkg & data-dock-action', row0Pin.dataset.pkg === 'org.smarttube.stable' && row0Pin.dataset.dockAction === 'pin');
    row0Pin.focus(); await row0Pin.click(); await hDock.flushMicrotasks();
    check('[BUG-119] dock Pin restores focus to matching row button (not body)', hDock.document.activeElement !== hDock.document.body && hDock.document.activeElement && hDock.document.activeElement.dataset.pkg === 'org.smarttube.stable');
    const hSib = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => call.url === '/api/status' ? makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true })) : makeJsonResponse(200, { ok: true })
    });
    await hSib.flushMicrotasks();
    const hdmiBtn = hSib.$('hdmiSleepBtn'), wakeSibling = hSib.allElements.find(e => e.dataset.act === 'hdmi_wake');
    hdmiBtn.focus(); await hdmiBtn.click(); hdmiBtn.disabled = true;
    await hSib.createdElements.filter(e => e.id === 'confirmCancelBtn').pop().click();
    checkEq('[BUG-124] modal close recovers focus to sibling button on non-Array HTMLCollection', wakeSibling, hSib.document.activeElement);
    const cfgD1 = deferred(); let cfgCalls = 0, sleepFail = true;
    const hCfg = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ wallpaperSource: 'ALL', clockStyle: 'THIN', sleepActive: false }));
        if (call.url === '/api/config') { cfgCalls++; return cfgCalls === 1 ? await cfgD1.promise : makeJsonResponse(200, { ok: true, message: 'config_saved' }); }
        if (call.url === '/api/action' && JSON.parse(call.body).action === 'sleep_timer') return sleepFail ? makeJsonResponse(503, { ok: false, error: 'service_unavailable' }) : makeJsonResponse(200, { ok: true, state: { sleepActive: true, sleepRemainingSec: 1 } });
        return makeJsonResponse(200, { ok: true });
      }
    });
    await hCfg.flushMicrotasks();
    hCfg.$('wpSourceSel').value = 'GRADIENT'; hCfg.$('wpSourceSel').dispatchEvent({ type: 'change', target: hCfg.$('wpSourceSel') });
    hCfg.$('wpSourceSel').value = 'CUSTOM'; hCfg.$('wpSourceSel').dispatchEvent({ type: 'change', target: hCfg.$('wpSourceSel') });
    await hCfg.flushMicrotasks();
    checkEq('[BUG-126] second wpSourceSel change succeeds', 'CUSTOM', hCfg.$('wpSourceSel').value);
    cfgD1.resolve(makeJsonResponse(503, { ok: false, error: 'service_unavailable' })); await hCfg.flushMicrotasks();
    checkEq('[BUG-126] stale failed wpSourceSel #1 does NOT clobber confirmed CUSTOM', 'CUSTOM', hCfg.$('wpSourceSel').value);
    hCfg.fetchCalls.length = 0; hCfg.$('wolNameIn').value = '   '; await hCfg.$('saveWolNameBtn').click(); await hCfg.flushMicrotasks();
    checkEq('[BUG-146][PROTO-036][PROTO-038] blank wolName sends 0 fetches', 0, hCfg.fetchCalls.length);
    check('[BUG-146][PROTO-038] blank wolName shows error toast', hCfg.$('toast').classList.contains('is-err'));
    hCfg.$('sleepSel').value = '60'; await hCfg.$('sleepBtn').click(); await hCfg.flushMicrotasks();
    checkEq('[BUG-146] failed sleep_timer rolls back #sleepSel to 0', '0', hCfg.$('sleepSel').value);
    const fileDef = deferred(), errJsonDef = deferred();
    const hEp = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
        if (call.url === '/api/screenshot') return { ok: false, status: 500, headers: { get() { return null; } }, async json() { return await errJsonDef.promise; } };
        return makeJsonResponse(200, { ok: true });
      }
    });
    await hEp.flushMicrotasks();
    hEp.$('backupFile').files = [{ name: 'b.json', size: 64, async text() { return await fileDef.promise; } }];
    hEp.$('backupFile').dispatchEvent({ type: 'change', target: hEp.$('backupFile') }); await hEp.flushMicrotasks();
    const shotP = hEp.$('shotBtn').click(); await hEp.flushMicrotasks();
    await hEp.$('logoutBtn').click();
    fileDef.resolve(JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } }));
    errJsonDef.resolve({ ok: false, error: 'screenshot_failed' }); await shotP; await hEp.flushMicrotasks();
    check('[BUG-127] post-logout backup file read does not open ghost modal', hEp.$('modalBg').classList.contains('hidden'));
    check('[BUG-127][BUG-147] post-logout apiRaw error JSON does not leak toast on login screen', hEp.$('toast').style.display === 'none');
    const upDef = deferred();
    const hUp = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => call.url === '/api/status' ? makeJsonResponse(200, sampleValidStatus()) : (call.url === '/api/wallpaper' ? await upDef.promise : makeJsonResponse(200, { ok: true }))
    });
    await hUp.flushMicrotasks();
    const png64 = padBytes([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A], 64);
    hUp.$('wpFile').files = [{ name: 'ok.png', size: 64, async arrayBuffer() { return png64; } }];
    const upP = hUp.$('wpUploadBtn').click(); await hUp.flushMicrotasks();
    checkEq('[BUG-127] #wpFile disabled during upload', true, hUp.$('wpFile').disabled);
    upDef.resolve(makeJsonResponse(200, { ok: true, message: 'saved' })); await upP; await hUp.flushMicrotasks();
    checkEq('[BUG-127] #wpFile re-enabled after upload', false, hUp.$('wpFile').disabled);
    const bgErrDef = deferred();
    const hToast = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => call.url === '/api/status' ? makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true })) : (call.url === '/api/action' ? await bgErrDef.promise : makeJsonResponse(200, { ok: true }))
    });
    await hToast.flushMicrotasks();
    const bgActP = hToast.$('nightBtn').click(); await hToast.flushMicrotasks();
    await hToast.$('rebootBtn').click();
    bgErrDef.resolve(makeJsonResponse(503, { ok: false, error: 'bridge_busy' })); await bgActP; await hToast.flushMicrotasks();
    checkEq('[BUG-147] error toast suppressed while modal open', 'none', hToast.$('toast').style.display);
    await hToast.createdElements.filter(e => e.id === 'rebootCancelBtn').pop().click();
    check('[BUG-147] queued error toast displayed after closeModal()', hToast.$('toast').style.display === 'flex' && hToast.$('toast').textContent.includes('Root-мост занят'));
    const rbPostDef = deferred(), rbLiteDef = deferred(); let rbLiteStage = 'online_before_down', rbLiteCalls = 0;
    const hRb = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
        if (call.url === '/api/action' && JSON.parse(call.body).action === 'reboot') return await rbPostDef.promise;
        if (call.url === '/api/status?scope=lite') {
          rbLiteCalls++;
          if (rbLiteStage === 'online_before_down') return makeJsonResponse(200, { ok: true });
          if (rbLiteStage === 'down') return makeJsonResponse(503, { ok: false, error: 'service_unavailable' });
          if (rbLiteStage === 'hang') return await rbLiteDef.promise;
          return makeJsonResponse(200, { ok: true });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await hRb.flushMicrotasks(); await hRb.$('rebootBtn').click();
    const rbConfirmP = hRb.createdElements.filter(e => e.id === 'rebootConfirmBtn').pop().click(); await hRb.flushMicrotasks();
    checkEq('[BUG-127][BUG-145] rebootBtn disabled via withBusy during reboot POST', true, hRb.$('rebootBtn').disabled);
    rbPostDef.resolve(makeJsonResponse(200, { ok: true, message: 'reboot_sent' })); await rbConfirmP; await hRb.flushMicrotasks();
    hRb.timers.fireAll(t => t.ms === 5000); await hRb.flushMicrotasks();
    check('[BUG-145][PROTO-036] reboot does NOT declare premature recovery before offline transition', !hRb.$('rebootBanner').classList.contains('hidden'));
    rbLiteStage = 'down'; hRb.timers.fireAll(t => t.ms === 3000); await hRb.flushMicrotasks();
    rbLiteStage = 'hang'; const beforeOverlap = rbLiteCalls; hRb.timers.fireAll(t => t.ms === 3000); await hRb.flushMicrotasks();
    hRb.document.visibilityState = 'visible'; hRb.document.dispatchEvent({ type: 'visibilitychange' });
    hRb.timers.fireAll(t => t.ms === 1000); await hRb.flushMicrotasks();
    checkEq('[BUG-145] visibilitychange does not spawn overlapping reboot ping', beforeOverlap + 1, rbLiteCalls);
    rbLiteDef.resolve(makeJsonResponse(200, { ok: true })); await hRb.flushMicrotasks();
    check('[BUG-145] reboot declares recovery once TV returns after offline', hRb.$('rebootBanner').classList.contains('hidden'));
  }

  // === 11f. [BUG-128][BUG-132][BUG-136][BUG-137][BUG-139][BUG-149][BUG-150][PROTO-036][PROTO-039][PROTO-040][SEC-018] Protocol Parity ===
  {
    let hangConfig = true;
    const h = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      location: { origin: 'http://192.168.0.50:8765', port: '8765' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') {
          return makeJsonResponse(200, sampleValidStatus({
            nowPlaying: { active: true, playing: false, title: 'Paused Track', artist: 'Artist', packageName: 'org.smarttube.stable' }
          }));
        }
        if (call.url === '/api/config' && hangConfig) {
          return await new Promise((_, reject) => {
            if (call.signal) call.signal.addEventListener('abort', () => { const e = new Error('abort'); e.name = 'AbortError'; reject(e); });
          });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();

    // PROTO-036: Paused Now Playing shows 'На паузе' badge
    check('[PROTO-036] paused Now Playing badge says На паузе',
      h.$('nowPlayingBar').textContent.includes('На паузе') && !h.$('nowPlayingBar').textContent.includes('Сейчас играет'),
      h.$('nowPlayingBar').textContent);

    // BUG-128: weather city save schedules >= 15000ms abort timeout (> 12s server geocode max, distinct from 25000ms lite poll)
    h.$('cityIn').value = 'Тюмень';
    const cityP = h.$('saveCityBtn').click();
    await h.flushMicrotasks();
    const cfgTimers = h.timers.list().map(t => t.ms);
    check('[BUG-128] weather city /api/config uses >=15000ms client timeout', cfgTimers.some(ms => ms >= 15000 && ms < 25000), `timers=${JSON.stringify(cfgTimers)}`);
    h.timers.fireAll(t => t.ms >= 8000 && t.ms < 25000);
    await cityP;
    hangConfig = false;

    // BUG-132: nightStart == nightEnd rejected locally (0 fetches)
    h.fetchCalls.length = 0;
    h.$('nightStartIn').value = '22';
    h.$('nightEndIn').value = '22';
    await h.$('saveNightHoursBtn').click();
    checkEq('[BUG-132] equal nightStart==nightEnd rejected client-side (0 fetches)', 0, h.fetchCalls.length);
    check('[BUG-132] equal nightStart==nightEnd shows error toast', h.$('toast').classList.contains('is-err'));

    // BUG-136 / BUG-137 / PROTO-036: unsupported v99, flat v1 (0 known sections), array section rejected BEFORE modal
    for (const [label, payload] of [
      ['v99 future schema', JSON.stringify({ schemaVersion: 99, appearance: { homeMode: 'DOCK' } })],
      ['flat v1 no sections', JSON.stringify({ schemaVersion: 1, mode: 'DOCK' })],
      ['array section', JSON.stringify({ schemaVersion: 3, appearance: ['bad'] })]
    ]) {
      h.$('backupFile').files = [{ name: 'bad.json', size: payload.length, async text() { return payload; } }];
      h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
      await h.flushMicrotasks();
      check(`[BUG-136][BUG-137][PROTO-036] ${label} rejected before opening modal`, h.$('modalBg').classList.contains('hidden'));
      check(`[BUG-136][BUG-137] ${label} shows err toast`, h.$('toast').classList.contains('is-err'), h.$('toast').textContent);
    }

    // BUG-150: coerced webRemote.port (80 -> 1024, 99999 -> 65535) triggers port-change disconnect warning
    const bkPort80 = JSON.stringify({ schemaVersion: 3, webRemote: { enabled: true, port: 80 } });
    h.$('backupFile').files = [{ name: 'p80.json', size: bkPort80.length, async text() { return bkPort80; } }];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();
    check('[BUG-150] coerced webRemote.port=80 warns about effective :1024 port change',
      !h.$('modalBg').classList.contains('hidden') && h.$('modalBody').textContent.includes(':1024'), h.$('modalBody').textContent);
    await h.createdElements.filter(e => e.id === 'backupCancelBtn').pop().click();

    // BUG-149: 3..63-byte valid-magic image upload rejected locally with invalid_image_magic (0 fetches)
    h.fetchCalls.length = 0;
    const tinyPng = new Uint8Array([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0, 0, 0, 0, 0]).buffer;
    h.$('wpFile').files = [{ name: 'tiny.png', size: 16, async arrayBuffer() { return tinyPng; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    checkEq('[BUG-149] 16-byte valid-magic PNG rejected locally (0 fetches)', 0, h.fetchCalls.length);
    check('[BUG-149] tiny upload shows invalid_image_magic toast', h.$('toast').textContent.includes('JPEG, PNG или WebP'));

    // PROTO-039 & SEC-018 & PROTO-010: open_url parity (UTF-8 >2048B, hex/octal IPv4, underscore host, backslash, BiDi U+202E)
    h.fetchCalls.length = 0;
    const multiByteUrl = 'https://example.com/' + 'я'.repeat(1100); // 1120 chars (<2048) but >2200 UTF-8 bytes!
    for (const badUrl of [
      multiByteUrl,
      'http://0x7f.0.0.1/a',
      'https://bad_host.example.com/a',
      'http://010.0.0.1/a',
      'https://example.com\\evil',
      'https://example.com/\u202Efoo'
    ]) {
      h.$('urlIn').value = badUrl;
      await h.$('openUrlBtn').click();
    }
    checkEq('[PROTO-039][PROTO-010][SEC-018] open_url client rejects UTF-8>2048B, hex/octal IPv4, underscore, backslash & BiDi (0 fetches)', 0, h.fetchCalls.length);
    h.$('urlIn').value = multiByteUrl;
    await h.$('openUrlBtn').click();
    check('[PROTO-039] multi-byte >2048B URL shows url_too_long message', h.$('toast').textContent.includes('2048'), h.$('toast').textContent);

    // PROTO-040: dead protected_package key removed from ERR_MAP
    check('[PROTO-040] dead ERR_MAP.protected_package removed', !/\bprotected_package\s*:/.test(scriptSrc));

    // BUG-139: surrogate-safe truncation in recent search chips (no lone high surrogate U+D800..U+DBFF)
    const hSurr = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
        return makeJsonResponse(200, { ok: true, result: 'pasted' });
      }
    });
    await hSurr.flushMicrotasks();
    hSurr.$('textInput').value = 'A'.repeat(22) + '🔥' + 'BC';
    await hSurr.$('sendTextBtn').click();
    await hSurr.flushMicrotasks();
    const chipTxt = hSurr.$('recentSearchRow').children[0] ? hSurr.$('recentSearchRow').children[0].textContent : '';
    const hasLoneHigh = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])/.test(chipTxt);
    checkEq('[BUG-139] recent search chip truncation produces 0 lone high surrogates', false, hasLoneHigh);
  }

  // === 11g. [BUG-118][BUG-133][BUG-134][BUG-135][BUG-138][BUG-141][BUG-143] CSS, A11y, Responsive & Unrooted UX ===
  {
    const fcMatch = cssSrc.match(/@media \(forced-colors:active\)\{([\s\S]*?)\}\s*(?:\n|@media)/);
    const fcCss = fcMatch ? fcMatch[1] : '';
    check('[BUG-118] forced-colors styles .wifi-bars .wb with forced-color-adjust:none & Highlight',
      fcCss.includes('.wifi-bars .wb') && fcCss.includes('Highlight') && fcCss.includes('CanvasText'));
    check('[BUG-135] .mob-nav uses position:fixed anchored to viewport bottom',
      /\.mob-nav\{[^}]*position:fixed/.test(cssSrc) && /@media \(min-width:900px\)\{[^}]*\.mob-nav\{display:none!important\}/.test(cssSrc));
    check('[BUG-141][UX-002] .grid2 button wraps long unbroken wolName cleanly without horizontal overflow',
      /\.grid2 button\{[^}]*white-space:normal[^}]*overflow-wrap:anywhere/.test(cssSrc));
    check('[BUG-138] @media (max-width:360px) defines compact rules for .mob-nav & #macIn',
      /@media \(max-width:360px\)\{[^}]*\.mob-nav button/.test(cssSrc));

    const hStatic = createHarness(html, scriptSrc);
    check('[BUG-133] #textInput placeholder shortened against desktop clipping',
      (hStatic.$('textInput').getAttribute('placeholder') || '').length <= 24);
    check('[BUG-133] #cityIn placeholder shortened against 390px clipping',
      (hStatic.$('cityIn').getAttribute('placeholder') || '').length <= 20);
    check('[BUG-133] #macIn placeholder shortened to AA:BB:CC:DD:EE:FF',
      (hStatic.$('macIn').getAttribute('placeholder') || '') === 'AA:BB:CC:DD:EE:FF');
    check('[BUG-138] #pinInput placeholder shortened for 320px',
      (hStatic.$('pinInput').getAttribute('placeholder') || '').length <= 14);

    // BUG-143: distinct aria-label on all three .copy-snip buttons
    const snipLabels = hStatic.allElements
      .filter(e => e.attributes.has('data-snip'))
      .map(e => e.getAttribute('aria-label') || '');
    checkEq('[BUG-143] 3 distinct non-empty aria-labels on copy-snip buttons', 3, new Set(snipLabels.filter(Boolean)).size);

    // BUG-134: unrooted #sleepHdmiOff is unchecked & disabled even when server sleepHdmiOff=true, with static fallback note
    const hUnroot = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: false, sleepHdmiOff: true }))
    });
    await hUnroot.flushMicrotasks();
    checkEq('[BUG-134] unrooted #sleepHdmiOff is disabled & unchecked (no misleading tick)', true,
      hUnroot.$('sleepHdmiOff').disabled && hUnroot.$('sleepHdmiOff').checked === false);
    check('[BUG-134] unrooted shows separate static #sleepFallbackNote',
      !!(hUnroot.$('sleepFallbackNote') && !hUnroot.$('sleepFallbackNote').classList.contains('hidden') &&
        hUnroot.$('sleepFallbackNote').textContent.includes('чёрный экран')));
  }

  // === 11h. [FEAT-002][FEAT-003] Pre-Import Backup Rollback & Uploaded Wallpaper Manager ===
  {
    let wpList = [
      { name: 'sunset_01.jpg', sizeBytes: 122880, modifiedMs: 1700000000000 },
      { name: 'alps_02.webp', sizeBytes: 245760, modifiedMs: 1699999000000 }
    ];
    let undoAvail = false;
    const h = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ backupUndoAvailable: undoAvail, hasBackupUndo: undoAvail, uploadedWallpapers: wpList }));
        if (call.url === '/api/backup' && call.method === 'POST') { undoAvail = true; return makeJsonResponse(200, { ok: true, result: 'backup_restored', message: 'backup_restored' }); }
        if (call.url === '/api/backup/rollback' && call.method === 'POST') { undoAvail = false; return makeJsonResponse(200, { ok: true, result: 'backup_rolled_back', message: 'backup_rolled_back' }); }
        if (call.url === '/api/wallpapers' && call.method === 'GET') return makeJsonResponse(200, { ok: true, wallpapers: wpList });
        if (call.url === '/api/wallpaper/select' && call.method === 'POST') { const nm = JSON.parse(call.body).name; return makeJsonResponse(200, { ok: true, result: 'wallpaper_selected:' + nm, message: 'wallpaper_selected:' + nm }); }
        if (call.url === '/api/wallpaper/delete' && call.method === 'POST') { const nm = JSON.parse(call.body).name; wpList = wpList.filter(w => w.name !== nm); return makeJsonResponse(200, { ok: true, result: 'wallpaper_deleted:' + nm, message: 'wallpaper_deleted:' + nm }); }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();
    // FEAT-002: rollback hidden when unavailable, revealed after backup import or status flag, calls POST /api/backup/rollback
    check('[FEAT-002] #backupUndoRow hidden when backupUndoAvailable=false', !!(h.$('backupUndoRow') && h.$('backupUndoRow').classList.contains('hidden')));
    const bkJson = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } });
    h.$('backupFile').files = [{ name: 'b.json', size: bkJson.length, async text() { return bkJson; } }];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') }); await h.flushMicrotasks();
    const bkOk = h.createdElements.filter(e => e.id === 'backupConfirmBtn').pop();
    if (bkOk) { await bkOk.click(); await h.flushMicrotasks(); }
    check('[FEAT-002] #backupUndoRow revealed after backup import', !!(h.$('backupUndoRow') && !h.$('backupUndoRow').classList.contains('hidden')));
    h.fetchCalls.length = 0;
    if (h.$('rollbackBackupBtn')) {
      await h.$('rollbackBackupBtn').click();
      check('[FEAT-002] rollback button opens confirmation modal (0 window.confirm)', !h.$('modalBg').classList.contains('hidden') && h.confirmCalls.length === 0);
      const rbOk = h.createdElements.filter(e => e.id === 'rollbackConfirmBtn').pop();
      if (rbOk) { await rbOk.click(); await h.flushMicrotasks(); }
      check('[FEAT-002] confirmed rollback sends POST /api/backup/rollback', h.fetchCalls.some(c => c.method === 'POST' && c.url === '/api/backup/rollback'));
    } else check('[FEAT-002] #rollbackBackupBtn exists in DOM', false, 'missing #rollbackBackupBtn');
    // FEAT-003: uploaded wallpaper manager renders text-only list (0 <img>/<svg>), selects & confirmed-deletes
    const wpBox = h.$('wpListBox');
    checkEq('[FEAT-003] #wpListBox renders 2 uploaded wallpapers', 2, wpBox ? wpBox.children.length : -1);
    if (wpBox) {
      const wpBadTags = [];
      walkTree(wpBox, el => { if (['SCRIPT', 'IMG', 'SVG', 'IFRAME', 'OBJECT'].includes(el.tagName)) wpBadTags.push(el.tagName); });
      checkEq('[FEAT-003] #wpListBox creates 0 dynamic <img>/<svg>/<script> tags', 0, wpBadTags.length);
    }
    h.fetchCalls.length = 0;
    if (h.$('wpListRefreshBtn')) {
      await h.$('wpListRefreshBtn').click(); await h.flushMicrotasks();
      check('[FEAT-003] #wpListRefreshBtn calls GET /api/wallpapers', h.fetchCalls.some(c => c.method === 'GET' && c.url === '/api/wallpapers'));
    } else check('[FEAT-003] #wpListRefreshBtn exists in DOM', false, 'missing #wpListRefreshBtn');
    h.fetchCalls.length = 0;
    const selectBtn = wpBox && wpBox.children[0] ? Array.from(wpBox.children[0].children).find(c => c.classList.contains('wp-select')) : null;
    if (selectBtn) {
      await selectBtn.click(); await h.flushMicrotasks();
      checkEq('[FEAT-003] select button sends POST /api/wallpaper/select', JSON.stringify({ name: 'sunset_01.jpg' }), h.fetchCalls[0] && h.fetchCalls[0].body);
      checkEq('[FEAT-003] select endpoint is /api/wallpaper/select', '/api/wallpaper/select', h.fetchCalls[0] && h.fetchCalls[0].url);
      const selToast = (h.$('toast') && h.$('toast').children.length >= 2) ? h.$('toast').children[1].textContent : '';
      checkEq('[R1-10] wallpaper_selected:<file> toast localized via OK_MAP (no raw protocol leak)', 'Обои применены на ТВ', selToast);
    } else check('[FEAT-003] .wp-select button rendered in #wpListBox', false, 'missing .wp-select');
    h.fetchCalls.length = 0;
    const delBtn = wpBox && wpBox.children[0] ? Array.from(wpBox.children[0].children).find(c => c.classList.contains('wp-del')) : null;
    if (delBtn) {
      await delBtn.click();
      check('[FEAT-003] delete opens confirm modal (0 immediate fetches, 0 window.confirm)', !h.$('modalBg').classList.contains('hidden') && h.fetchCalls.length === 0 && h.confirmCalls.length === 0);
      const delOk = h.createdElements.filter(e => e.id === 'wpDeleteConfirmBtn').pop();
      if (delOk) { await delOk.click(); await h.flushMicrotasks(); }
      check('[FEAT-003] confirmed delete sends POST /api/wallpaper/delete', h.fetchCalls.some(c => c.method === 'POST' && c.url === '/api/wallpaper/delete' && JSON.parse(c.body).name === 'sunset_01.jpg'));
      checkEq('[FEAT-003] #wpListBox refreshed to 1 remaining wallpaper', 1, wpBox.children.length);
      const delToast = (h.$('toast') && h.$('toast').children.length >= 2) ? h.$('toast').children[1].textContent : '';
      checkEq('[R1-10] wallpaper_deleted:<file> toast localized via OK_MAP (no raw protocol leak)', 'Обои удалены с ТВ', delToast);
    } else check('[FEAT-003] .wp-del button rendered in #wpListBox', false, 'missing .wp-del');
    const modalCss = (html.match(/\.modal\{[^}]+\}/) || [''])[0];
    check('[R1-10] .modal CSS rule includes overflow-wrap:anywhere', /overflow-wrap\s*:\s*anywhere/i.test(modalCss), modalCss);
  }

  // [R1-09][MUT-039] Stale sessionEpoch response rejection in api() MUST force ok=false even on HTTP 200
  {
    const dAction = deferred();
    const probeSrc = scriptSrc.replace(/\}\)\(\);\s*$/, '\n  window.__r1Api = api;\n})();');
    const h = createHarness(html, probeSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
        if (call.url === '/api/action') return dAction.promise;
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();
    check('[R1-09][MUT-039] VM probe exposed real api() function', typeof h.window.__r1Api === 'function');
    if (typeof h.window.__r1Api === 'function') {
      const pending = h.window.__r1Api('POST', '/api/action', { action: 'night_toggle' });
      // Logout bumps sessionEpoch while api() request is in flight
      h.$('logoutBtn').click();
      dAction.resolve(makeJsonResponse(200, { ok: true, result: 'night_updated', message: 'night_updated' }));
      const staleRes = await pending;
      checkEq('[R1-09][MUT-039] stale api() result sets stale=true after sessionEpoch bump', true, staleRes.stale);
      checkEq('[R1-09][MUT-039] stale api() result forces ok=false despite HTTP 200', false, staleRes.ok);
    }
  }

  // [R1-01][R1-10] Idempotent backup_unchanged response shows localized toast and does not unhide #backupUndoRow
  {
    const h = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ backupUndoAvailable: false, hasBackupUndo: false }));
        if (call.url === '/api/backup' && call.method === 'POST') {
          return makeJsonResponse(200, { ok: true, result: 'backup_unchanged', message: 'backup_unchanged', changed: false });
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();
    const bkJson = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } });
    h.$('backupFile').files = [{ name: 'b.json', size: bkJson.length, async text() { return bkJson; } }];
    h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
    await h.flushMicrotasks();
    const bkOk = h.createdElements.filter(e => e.id === 'backupConfirmBtn').pop();
    if (bkOk) { await bkOk.click(); await h.flushMicrotasks(); }
    check('[R1-01][R1-10] backup_unchanged keeps #backupUndoRow hidden when changed=false',
      !!(h.$('backupUndoRow') && h.$('backupUndoRow').classList.contains('hidden')));
    const unchToast = (h.$('toast') && h.$('toast').children.length >= 2) ? h.$('toast').children[1].textContent : '';
    checkEq('[R1-01][R1-10] backup_unchanged toast localized via OK_MAP',
      'Настройки уже совпадают с бэкапом', unchToast);
  }

  // [R2-05] CSS cascade & 320px responsive wrap contracts (.card before .offline-banner/.tel-stale/.notice; .wp-row wraps at <=440px)
  {
    const styleBlock = (html.match(/<style>([\s\S]*?)<\/style>/) || ['', ''])[1];
    const cardIdx = styleBlock.search(/(?:^|\n)\.card\{/), offlineIdx = styleBlock.search(/(?:^|\n)(?:\.card)?\.offline-banner\{/);
    const telStaleIdx = styleBlock.search(/(?:^|\n)(?:\.card)?\.tel-stale\{/), noticeIdx = styleBlock.search(/(?:^|\n)(?:\.card)?\.notice\{/);
    check('[R2-05] .card rule found in <style>', cardIdx >= 0, `cardIdx=${cardIdx}`);
    check('[R2-05] .offline-banner wins cascade over .card (defined after .card or qualified .card.offline-banner)', offlineIdx > cardIdx || /\.card\.offline-banner\{/.test(styleBlock), `cardIdx=${cardIdx} offlineIdx=${offlineIdx}`);
    check('[R2-05] .tel-stale wins cascade over .card (defined after .card or qualified .card.tel-stale)', telStaleIdx > cardIdx || /\.card\.tel-stale\{/.test(styleBlock), `cardIdx=${cardIdx} telStaleIdx=${telStaleIdx}`);
    check('[R2-05] .notice wins cascade over .card (defined after .card or qualified .card.notice)', noticeIdx > cardIdx || /\.card\.notice\{/.test(styleBlock), `cardIdx=${cardIdx} noticeIdx=${noticeIdx}`);
    const wpRowCss = (styleBlock.match(/\.wp-row\{[^}]+\}/) || [''])[0];
    check('[R2-05] .wp-row allows flex-wrap:wrap for narrow mobile viewports', /flex-wrap\s*:\s*wrap/i.test(wpRowCss), wpRowCss);
    const mq440 = (styleBlock.match(/@media\s*\(max-width:440px\)\{([\s\S]*?)\}\s*(?:\n|$)/) || ['', ''])[1];
    check('[R2-05] @media (max-width:440px) gives .wp-row .wp-name flex-basis:100%', /\.wp-row\s+\.wp-name[^{]*\{[^}]*flex-basis\s*:\s*100%/.test(mq440) || /\.dock-row\s+span\s*,\s*\.wp-row\s+\.wp-name\s*\{[^}]*flex-basis\s*:\s*100%/.test(mq440), mq440);
  }

  for (const id of Object.keys(WAVE42C1_CASES)) {
    await WAVE42C1_CASES[id]({ html, scriptSrc, check, checkEq });
  }
}

export async function runWave42c1OnlyCase(id, ctx) {
  const fn = WAVE42C1_CASES[id];
  if (typeof fn !== 'function') return false;
  await fn(ctx);
  return true;
}

const mkAuth = (html, scriptSrc, fetchHandler, extra = {}) => createHarness(html, scriptSrc, Object.assign({ initialSessionStorage: { ambient_home_pin_v3: '739104' }, fetchHandler }, extra));
const abortPromise = sig => new Promise((_, rej) => { if (sig) sig.addEventListener('abort', () => { const e = new Error('abort'); e.name = 'AbortError'; rej(e); }); });
const mkAbortErr = () => Object.assign(new Error('abort'), { name: 'AbortError' });

const WAVE42C1_CASES = {
  async 'BUG-025'({ html, scriptSrc, check, checkEq }) {
    const cssSrc = (html.match(/<style>([\s\S]*?)<\/style>/) || ['', ''])[1];
    const h = mkAuth(html, scriptSrc, async c => c.url === '/api/status'
      ? makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: false }))
      : makeJsonResponse(200, { ok: true, result: 'media_stop', message: 'media_stop' }));
    await h.flushMicrotasks();
    const stopBtn = h.allElements.find(e => e.dataset.act === 'media_stop');
    let insideMedia = false;
    for (let p = stopBtn; p; p = p.parentNode) if (p === h.$('mediaCard')) insideMedia = true;
    check('[BUG-025] media_stop button rendered inside #mediaCard', !!(stopBtn && stopBtn.tagName === 'BUTTON' && insideMedia));
    check('[BUG-025] media_stop has aria-label & enabled unrooted', !!(stopBtn && (stopBtn.getAttribute('aria-label') || '').length > 3 && !stopBtn.disabled && !stopBtn.attributes.has('data-bridge')));
    check('[BUG-025] CSS grid6 enforces >=2.75rem touch target & narrow 3-col wrap', /\.grid6\b[^{]*\{[^}]*repeat\(6,minmax\(0,1fr\)\)/.test(cssSrc) && /@media\s*\(max-width:400px\)\{[^}]*\.grid6\{[^}]*repeat\(3,minmax\(0,1fr\)\)/.test(cssSrc));
    if (stopBtn) {
      h.fetchCalls.length = 0;
      await stopBtn.click(); await h.flushMicrotasks();
      checkEq('[BUG-025] media_stop sends POST /api/action {action:"media_stop"}', JSON.stringify({ action: 'media_stop' }), h.fetchCalls[0] && h.fetchCalls[0].body);
      check('[BUG-025] media_stop shows Russian toast', h.$('toast').textContent.includes('Воспроизведение остановлено'), h.$('toast').textContent);
    }
  },

  async 'BUG-026'({ html, scriptSrc, check, checkEq }) {
    let playDef = null;
    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true, nowPlaying: { active: true, playing: false, title: 'Track', artist: 'Art' } }));
      if (c.url === '/api/action' && JSON.parse(c.body).action === 'media_play_pause' && playDef === 'DEFER') { playDef = deferred(); return await playDef.promise; }
      return makeJsonResponse(200, { ok: true, result: 'ok' });
    });
    await h.flushMicrotasks();
    h.document.activeElement = h.document.body;
    playDef = 'DEFER'; h.fetchCalls.length = 0;
    for (let i = 0; i < 5; i++) h.document.dispatchEvent({ type: 'keydown', key: ' ', code: 'Space', repeat: false, preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[BUG-026] 5 rapid Space presses gated to 1 in-flight media_play_pause', 1, h.fetchCalls.length);
    playDef.resolve(makeJsonResponse(200, { ok: true, result: 'media_play_pause', state: { nowPlaying: { active: true, playing: true, title: 'Track', artist: 'Art' } } }));
    await h.flushMicrotasks();
    checkEq('[BUG-026] Space updates #npBadge from На паузе to Сейчас играет', 'Сейчас играет', h.$('npBadge').textContent);
    h.fetchCalls.length = 0;
    h.document.dispatchEvent({ type: 'keydown', key: 'ь', code: 'KeyM', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[BUG-026] Russian layout KeyM (ь) triggers volume_mute', JSON.stringify({ action: 'volume_mute' }), h.fetchCalls[0] && h.fetchCalls[0].body);
    h.fetchCalls.length = 0;
    h.document.dispatchEvent({ type: 'keydown', key: 'р', code: 'KeyH', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[BUG-026] Russian layout KeyH (р) triggers Home key 3', JSON.stringify({ code: 3 }), h.fetchCalls[0] && h.fetchCalls[0].body);
    await h.$('kbdToggle').click();
    h.fetchCalls.length = 0;
    h.document.dispatchEvent({ type: 'keydown', key: 'ь', code: 'KeyM', preventDefault() {} });
    h.document.dispatchEvent({ type: 'keydown', key: 'р', code: 'KeyH', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[BUG-026] #kbdToggle OFF blocks Russian KeyM/KeyH', 0, h.fetchCalls.length);
  },

  async 'BUG-027'({ html, scriptSrc, check, checkEq }) {
    let liteBridge = true;
    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      if (c.url === '/api/status?scope=lite') return makeJsonResponse(200, { ok: true, bridgeAvailable: liteBridge });
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();
    await h.$('modePad').click();
    const pad = h.$('touchpad');
    const tap = id => { pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: id }); pad.dispatchEvent({ type: 'pointerup', clientX: 51, clientY: 51, button: 0, pointerId: id }); };
    h.fetchCalls.length = 0; tap(9); await h.$('modeDpad').click();
    h.timers.fireAll(t => t.ms === 220); await h.flushMicrotasks();
    checkEq('[BUG-027] selectNavTab cancels pending tap OK key 23', 0, h.fetchCalls.length);
    await h.$('modePad').click();
    h.fetchCalls.length = 0; tap(10); await h.$('rebootBtn').click();
    h.timers.fireAll(t => t.ms === 220); await h.flushMicrotasks();
    checkEq('[BUG-027] openModal cancels pending tap OK key 23', 0, h.fetchCalls.length);
    await h.createdElements.filter(e => e.id === 'rebootCancelBtn').pop().click();
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 7 });
    pad.dispatchEvent({ type: 'lostpointercapture', pointerId: 7 });
    check('[BUG-027] lostpointercapture clears .pad-active', !pad.classList.contains('pad-active'));
    h.fetchCalls.length = 0;
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 8 });
    pad.dispatchEvent({ type: 'pointerup', clientX: 120, clientY: 50, button: 0, pointerId: 8 });
    await h.flushMicrotasks();
    checkEq('[BUG-027] swipe works immediately after lostpointercapture (not frozen)', 22, h.fetchCalls[0] && JSON.parse(h.fetchCalls[0].body).code);
    // BUG-027 fallback when setPointerCapture() throws: window pointerup/pointercancel clears padDown & cleans up listeners
    let winPtrBound = 0;
    const origWinAdd = h.window.addEventListener.bind(h.window), origWinRem = h.window.removeEventListener.bind(h.window);
    h.window.addEventListener = (ev, fn) => { if (ev === 'pointerup' || ev === 'pointercancel') winPtrBound++; origWinAdd(ev, fn); };
    h.window.removeEventListener = (ev, fn) => { if (ev === 'pointerup' || ev === 'pointercancel') winPtrBound--; origWinRem(ev, fn); };
    pad.setPointerCapture = () => { throw new Error('InvalidStateError'); };
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 31 });
    h.window.dispatchEvent({ type: 'pointerup', pointerId: 32 });
    checkEq('[BUG-027] window fallback ignores unrelated pointerId', true, pad.classList.contains('pad-active') && winPtrBound === 2);
    h.window.dispatchEvent({ type: 'pointerup', pointerId: 31 });
    checkEq('[BUG-027] window pointerup after setPointerCapture throw clears .pad-active & detaches fallback', true, !pad.classList.contains('pad-active') && winPtrBound === 0);
    h.fetchCalls.length = 0;
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 33 });
    pad.dispatchEvent({ type: 'pointerup', clientX: 120, clientY: 50, button: 0, pointerId: 33 });
    await h.flushMicrotasks();
    checkEq('[BUG-027] next swipe works after window pointerup & inner release detaches fallback', true, (h.fetchCalls[0] && JSON.parse(h.fetchCalls[0].body).code === 22) && winPtrBound === 0);
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 34 });
    h.window.dispatchEvent({ type: 'pointercancel', pointerId: 34 });
    checkEq('[BUG-027] window pointercancel after setPointerCapture throw clears .pad-active & detaches fallback', true, !pad.classList.contains('pad-active') && winPtrBound === 0);
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 35 });
    h.window.dispatchEvent({ type: 'blur' });
    checkEq('[BUG-027] blur cleans up window pointer fallback listeners', 0, winPtrBound);
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 36 });
    h.document.visibilityState = 'hidden'; h.document.dispatchEvent({ type: 'visibilitychange' });
    checkEq('[BUG-027] visibilitychange(hidden) cleans up window pointer fallback listeners', 0, winPtrBound);
    h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 37 });
    await h.$('modeDpad').click();
    checkEq('[BUG-027] tab switch cleans up window pointer fallback listeners', 0, winPtrBound);
    await h.$('modePad').click();
    tap(11); liteBridge = false; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    checkEq('[BUG-027] applyBridgeMode(false) cancels pending 220ms tapTimer', 0, h.timers.list().filter(t => t.ms === 220).length);
    liteBridge = true; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 38 });
    const preLogoutBound = winPtrBound;
    await h.$('logoutBtn').click();
    checkEq('[BUG-027] logout cleans up window pointer fallback listeners', '2->0', `${preLogoutBound}->${winPtrBound}`);
  },

  async 'BUG-028'({ html, scriptSrc, check, checkEq }) {
    const h = mkAuth(html, scriptSrc, async c => c.url === '/api/status' ? makeJsonResponse(200, sampleValidStatus()) : makeJsonResponse(200, { ok: true, message: 'saved' }));
    await h.flushMicrotasks();
    const enc = s => new TextEncoder().encode(s);
    const bads = [
      { name: 'zero.jpg', type: 'image/jpeg', size: 128, async arrayBuffer() { return new Uint8Array(128).buffer; } },
      { name: 'bom.jpg', type: 'image/jpeg', size: 128, async arrayBuffer() { return padBytes([0xEF, 0xBB, 0xBF, ...enc('<svg xmlns="http://w3.org/2000/svg"/>')], 128); } },
      { name: 'img.png', type: 'image/png', size: 128, async arrayBuffer() { return padBytes([0x42, 0x4D, 0x36, 0x00], 128); } },
      { name: 'bin.jpg', type: 'application/octet-stream', size: 128, async arrayBuffer() { return padBytes([0x4D, 0x5A, 0x90, 0x00], 128); } },
      { name: 'oversized_lie.jpg', type: 'image/jpeg', size: 1024, async arrayBuffer() { const b = new Uint8Array(10 * 1024 * 1024 + 1); b[0] = 0xFF; b[1] = 0xD8; b[2] = 0xFF; return b.buffer; } }
    ];
    h.fetchCalls.length = 0;
    for (const f of bads) {
      h.$('wpFile').files = [f];
      h.$('wpFile').dispatchEvent({ type: 'change', target: h.$('wpFile') });
      await h.flushMicrotasks();
      check(`[BUG-028] invalid ${f.name} keeps #wpPreview hidden`, h.$('wpPreview').classList.contains('hidden'));
      await h.$('wpUploadBtn').click(); await h.flushMicrotasks();
    }
    checkEq('[BUG-028] 5 spoofed/BOM-SVG/BMP/EXE/oversized uploads blocked locally (0 POSTs)', 0, h.fetchCalls.length);
    checkEq('[BUG-028] 0 ObjectURLs created for invalid preview files', 0, h.createdUrls.size);
    const goodJpg = padBytes([0xFF, 0xD8, 0xFF, 0xE0], 128);
    h.$('wpFile').files = [{ name: 'ok.jpg', type: 'image/jpeg', size: 128, async arrayBuffer() { return goodJpg; } }];
    h.$('wpFile').dispatchEvent({ type: 'change', target: h.$('wpFile') });
    await h.flushMicrotasks();
    check('[BUG-028] valid JPEG creates preview', !h.$('wpPreview').classList.contains('hidden') && h.$('wpPreview').src.startsWith('blob:'));
    const u = h.$('wpPreview').src; h.$('wpPreview').dispatchEvent({ type: 'error' });
    check('[BUG-028] #wpPreview error revokes ObjectURL & hides preview', h.$('wpPreview').classList.contains('hidden') && h.revokedUrls.includes(u));
    const slowSlice = deferred(), urlsBefore = h.createdUrls.size;
    h.$('wpFile').files = [{ name: 'race.jpg', type: 'image/jpeg', size: 128, slice: () => ({ arrayBuffer: () => slowSlice.promise }), async arrayBuffer() { return goodJpg; } }];
    h.$('wpFile').dispatchEvent({ type: 'change', target: h.$('wpFile') }); await h.flushMicrotasks();
    await h.$('wpUploadBtn').click(); await h.flushMicrotasks();
    slowSlice.resolve(goodJpg.slice(0, 12)); await h.flushMicrotasks();
    check('[BUG-028] late slice() after clearWpPreview() keeps #wpPreview hidden & leaks 0 ObjectURLs', h.$('wpPreview').classList.contains('hidden') && h.createdUrls.size === urlsBefore);
  },

  async 'CONCURRENCY-007'({ html, scriptSrc, check, checkEq }) {
    let fullDef = null, liteDef = null, fullFail = false, liteCalls = 0, liteAbortMode = 'none';
    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        if (fullDef === 'DEFER') { fullDef = deferred(); return await fullDef.promise; }
        if (fullFail) throw new TypeError('offline');
        return makeJsonResponse(200, sampleValidStatus({ apps: [{ package: 'com.fresh.app', label: 'FreshApp', virtual: false }] }));
      }
      if (c.url === '/api/status?scope=lite') {
        liteCalls++;
        if (liteAbortMode === 'abort') return await abortPromise(c.signal);
        if (liteDef === 'DEFER') { liteDef = deferred(); return await liteDef.promise; }
        return makeJsonResponse(200, { ok: true, volume: { level: 8, max: 15, muted: false } });
      }
      if (c.url === '/api/wallpaper') return makeJsonResponse(200, { ok: true, message: 'saved' });
      if (c.url === '/api/wallpapers') return makeJsonResponse(200, { ok: true, wallpapers: [{ name: 'new.jpg', sizeBytes: 1024 }] });
      return makeJsonResponse(200, { ok: true, message: 'reboot_sent' });
    });
    await h.flushMicrotasks();
    fullDef = 'DEFER'; const refP = h.$('refreshBtn').click(); await h.flushMicrotasks();
    checkEq('[CONCURRENCY-007] loadStatus() clears pending 25s pollTimer on start', 0, h.timers.list().filter(t => t.ms === 25000).length);
    h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    fullDef.resolve(makeJsonResponse(200, sampleValidStatus({ apps: [{ package: 'com.updated.app', label: 'UpdatedApp', virtual: false }] })));
    await refP; await h.flushMicrotasks();
    check('[CONCURRENCY-007] lite poll does not preempt full loadStatus app list', h.$('appsBox').textContent.includes('UpdatedApp'));
    liteDef = 'DEFER'; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    const ovFail = liteDef; liteDef = null;
    fullDef = 'DEFER'; const refOv1 = h.$('refreshBtn').click(); await h.flushMicrotasks();
    fullDef.resolve(makeJsonResponse(200, sampleValidStatus({ volume: { level: 13, max: 15, muted: false } }))); await refOv1; await h.flushMicrotasks();
    if (ovFail && ovFail.reject) { ovFail.reject(new TypeError('late overlap fail')); await h.flushMicrotasks(); }
    check('[CONCURRENCY-007] overlapping lite error after full loadStatus r.ok keeps UI online', h.$('offlineBanner').classList.contains('hidden') && h.$('badge').textContent !== 'Нет связи');
    liteDef = 'DEFER'; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    const ovOk = liteDef; liteDef = null;
    fullDef = 'DEFER'; const refOv2 = h.$('refreshBtn').click(); await h.flushMicrotasks();
    fullDef.resolve(makeJsonResponse(200, sampleValidStatus({ volume: { level: 13, max: 15, muted: false } }))); await refOv2; await h.flushMicrotasks();
    if (ovOk && ovOk.resolve) { ovOk.resolve(makeJsonResponse(200, { ok: true, volume: { level: 2, max: 15, muted: false } })); await h.flushMicrotasks(); }
    checkEq('[CONCURRENCY-007] overlapping lite 200 after full loadStatus r.ok does not overwrite fresh state', '13/15', h.$('volVal').textContent);
    const beforeNextPoll = liteCalls; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    check('[CONCURRENCY-007] 25s pollTimer remains active after overlapping lite poll discarded', liteCalls > beforeNextPoll);
    liteDef = 'DEFER'; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    const staleLite = liteDef; liteDef = null; fullDef = null;
    await h.$('refreshBtn').click(); await h.flushMicrotasks();
    staleLite.reject(new TypeError('stale network fail')); await h.flushMicrotasks();
    check('[CONCURRENCY-007] stale lite error does not flip online UI offline', h.$('offlineBanner').classList.contains('hidden') && h.$('badge').textContent !== 'Нет связи');
    liteAbortMode = 'abort'; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    h.document.visibilityState = 'hidden'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    check('[CONCURRENCY-007] visibilitychange(hidden) abort does not trigger false #offlineBanner', h.$('offlineBanner').classList.contains('hidden') && h.$('badge').textContent !== 'Нет связи');
    liteAbortMode = 'none'; fullDef = null;
    h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    liteDef = 'DEFER'; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    const l1 = liteDef;
    h.document.visibilityState = 'hidden'; h.document.dispatchEvent({ type: 'visibilitychange' });
    h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    liteDef = 'DEFER'; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    const l2 = liteDef; liteDef = null; const callsAfterL2 = liteCalls;
    if (l1 && l1.reject && l2 && l2.resolve) {
      l1.reject(mkAbortErr()); await h.flushMicrotasks();
      h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
      checkEq('[CONCURRENCY-007] stale aborted lite poll does not clear active litePollInFlight', callsAfterL2, liteCalls);
      l2.resolve(makeJsonResponse(200, { ok: true })); await h.flushMicrotasks();
    } else check('[CONCURRENCY-007] stale aborted lite poll does not clear active litePollInFlight', false, 'lite polls did not arm');
    await h.$('nightBtn').click(); await h.flushMicrotasks();
    h.document.visibilityState = 'hidden'; h.document.dispatchEvent({ type: 'visibilitychange' });
    fullFail = true; h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    check('[CONCURRENCY-007] failed visibilitychange loadStatus re-arms 25s pollTimer', h.timers.list().some(t => t.ms === 25000));
    fullFail = false; await h.$('rebootBtn').click();
    await h.createdElements.filter(e => e.id === 'rebootConfirmBtn').pop().click(); await h.flushMicrotasks();
    h.document.visibilityState = 'hidden'; h.document.dispatchEvent({ type: 'visibilitychange' });
    h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    await h.$('rebootBannerHide').click();
    check('[CONCURRENCY-007] #rebootBannerHide re-arms 25s pollTimer', h.timers.list().some(t => t.ms === 25000));
    const png64 = padBytes([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A], 64);
    h.$('wpFile').files = [{ name: 'w.png', size: 64, async arrayBuffer() { return png64; } }];
    await h.$('wpUploadBtn').click(); await h.flushMicrotasks();
    h.document.visibilityState = 'hidden'; h.document.dispatchEvent({ type: 'visibilitychange' });
    h.fetchCalls.length = 0; h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    check('[CONCURRENCY-007] pending wallpaper refresh survives tab hide/show', h.fetchCalls.some(c => c.url === '/api/wallpapers'));
  },

  async 'CONCURRENCY-008'({ html, scriptSrc, check, checkEq }) {
    let curIn = 0, maxStep = 0, maxKey = 0, stepN = 0, keyN = 0, deferKey = false, failVolSet = false;
    const defs = {};
    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        if (defs.poll) return await defs.poll.promise;
        return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true, volume: { level: 9, max: 15, muted: false }, activeDisplayFps: 60, sleepActive: false, wallpaperLocked: false, uploadedWallpapers: [{ name: 'a.jpg', sizeBytes: 100 }, { name: 'b.jpg', sizeBytes: 100 }] }));
      }
      if (c.url === '/api/action') {
        const b = JSON.parse(c.body);
        if (b.action === 'volume_set') return failVolSet ? makeJsonResponse(503, { ok: false, error: 'service_unavailable' }) : makeJsonResponse(200, { ok: true, state: { volume: { level: b.level, max: 15, muted: false } } });
        if (b.action === 'volume_step') { stepN++; curIn++; maxStep = Math.max(maxStep, curIn); const d = deferred(); defs['step' + stepN] = d; try { return await d.promise; } finally { curIn--; } }
        if (b.action === 'afr' && defs.afr) return await defs.afr.promise;
        if (b.action === 'night_on' && defs.nightOn) return await defs.nightOn.promise;
        if (b.action === 'night_off') return makeJsonResponse(200, { ok: true, state: { nightActive: false, nightMode: 'OFF' } });
        if (b.action === 'sleep_timer' && defs.sleep) return await defs.sleep.promise;
      }
      if (c.url === '/api/key' && deferKey) { keyN++; curIn++; maxKey = Math.max(maxKey, curIn); const d = deferred(); defs['key' + keyN] = d; try { return await d.promise; } finally { curIn--; } }
      if (c.url === '/api/text' && defs.text) return await defs.text.promise;
      if (c.url === '/api/open_url' && defs.url) return await defs.url.promise;
      if (c.url === '/api/wallpapers') return defs.wpList ? await defs.wpList.promise : makeJsonResponse(200, { ok: true, wallpapers: [{ name: 'b.jpg', sizeBytes: 100 }] });
      if (c.url === '/api/wallpaper/delete') return makeJsonResponse(200, { ok: true, message: 'wallpaper_deleted' });
      if (c.url === '/api/config' && defs.wpLock) return await defs.wpLock.promise;
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();
    defs.poll = deferred(); defs.afr = deferred(); defs.sleep = deferred(); defs.wpLock = deferred();
    const pollP = h.$('refreshBtn').click(); await h.flushMicrotasks();
    const afrP = h.$('afrRow').children[1].click();
    h.$('sleepSel').value = '45'; const slpP = h.$('sleepBtn').click();
    h.$('wpLockChk').checked = true; h.$('wpLockChk').dispatchEvent({ type: 'change', target: h.$('wpLockChk') }); await h.flushMicrotasks();
    defs.poll.resolve(makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true, activeDisplayFps: 60, sleepActive: false, wallpaperLocked: false })));
    await pollP; await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] stale poll does not clobber in-flight sleepSel', '45', h.$('sleepSel').value);
    checkEq('[CONCURRENCY-008] stale poll does not clobber in-flight wpLockChk', true, h.$('wpLockChk').checked);
    defs.afr.resolve(makeJsonResponse(200, { ok: true, state: { activeDisplayFps: 24 } }));
    defs.sleep.resolve(makeJsonResponse(200, { ok: true, state: { sleepActive: true, sleepRemainingSec: 2700 } }));
    defs.wpLock.resolve(makeJsonResponse(200, { ok: true }));
    await afrP; await slpP; await h.flushMicrotasks(); defs.poll = defs.afr = defs.sleep = defs.wpLock = null;
    checkEq('[CONCURRENCY-008] AFR 24 Hz confirmed after poll', 'true', h.$('afrRow').children[1].getAttribute('aria-pressed'));
    h.$('volUpBtn').click(); h.$('volUpBtn').click(); h.$('volUpBtn').click(); await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] rapid 3x stepVolume keeps max concurrent <= 1', 1, maxStep);
    defs.step1.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 10, max: 15, muted: false } } })); await h.flushMicrotasks();
    if (defs.step2) defs.step2.resolve(makeJsonResponse(503, { ok: false, error: 'service_unavailable' })); await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] partial failure rolls back to succeeded step 10 (not 9)', '10', String(h.$('volSlider').value));
    h.$('volUpBtn').classList.remove('key-ok'); const prevStepN = stepN;
    h.$('volUpBtn').click(); await h.flushMicrotasks(); const supStep = defs['step' + (prevStepN + 1)];
    h.$('volSlider').value = '4'; h.$('volSlider').dispatchEvent({ type: 'change', target: h.$('volSlider') }); await h.flushMicrotasks();
    if (supStep) { supStep.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 11, max: 15, muted: false } } })); await h.flushMicrotasks(); }
    checkEq('[CONCURRENCY-008] superseded drainVolumeSteps does not flash key-ok', false, h.$('volUpBtn').classList.contains('key-ok'));
    failVolSet = true; h.$('volSlider').value = '12'; h.$('volSlider').dispatchEvent({ type: 'change', target: h.$('volSlider') }); await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] superseded drainVolumeSteps does not corrupt lastConfirmedVol', '4', String(h.$('volSlider').value));
    failVolSet = false; const prevStepN2 = stepN;
    h.$('volUpBtn').click(); await h.flushMicrotasks(); const supStep2 = defs['step' + (prevStepN2 + 1)];
    h.$('volSlider').value = '4'; h.$('volSlider').dispatchEvent({ type: 'change', target: h.$('volSlider') }); await h.flushMicrotasks();
    h.$('volUpBtn').click(); await h.flushMicrotasks();
    if (supStep2) { supStep2.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 11, max: 15, muted: false } } })); await h.flushMicrotasks(); }
    const postStep = defs['step' + (prevStepN2 + 2)];
    check('[CONCURRENCY-008] superseded drainVolumeSteps preserves newer pendingVolDelta after sendVolume()', !!postStep);
    if (postStep) { postStep.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 6, max: 15, muted: false } } })); await h.flushMicrotasks(); }
    checkEq('[CONCURRENCY-008] newer step after sendVolume() updates slider to server level 6', '6', String(h.$('volSlider').value));
    h.document.activeElement = h.document.body; deferKey = true;
    for (let i = 0; i < 4; i++) h.document.dispatchEvent({ type: 'keydown', key: 'ArrowDown', repeat: false, preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] rapid ArrowDown burst keeps max concurrent /api/key <= 1', 1, maxKey);
    for (let i = 1; i <= keyN; i++) if (defs['key' + i]) { defs['key' + i].resolve(makeJsonResponse(200, { ok: true })); await h.flushMicrotasks(); }
    const s1KeyIdx = keyN + 1;
    h.allElements.find(e => e.dataset.key === '19').click(); await h.flushMicrotasks();
    h.$('logoutBtn').click(); h.$('pinInput').value = '739104'; await h.$('pinBtn').click(); await h.flushMicrotasks();
    h.fetchCalls.length = 0;
    h.allElements.find(e => e.dataset.key === '19').click(); h.allElements.find(e => e.dataset.key === '20').click(); await h.flushMicrotasks();
    const s2FirstIdx = keyN;
    if (defs['key' + s1KeyIdx]) { defs['key' + s1KeyIdx].reject(mkAbortErr()); await h.flushMicrotasks(); }
    if (defs['key' + s2FirstIdx]) { defs['key' + s2FirstIdx].resolve(makeJsonResponse(200, { ok: true })); await h.flushMicrotasks(); }
    checkEq('[CONCURRENCY-008] stale session-1 key AbortError does not wipe session-2 keyQueue', true, h.fetchCalls.some(c => c.url === '/api/key' && JSON.parse(c.body).code === 20));
    if (defs['key' + keyN]) { defs['key' + keyN].resolve(makeJsonResponse(200, { ok: true })); await h.flushMicrotasks(); }
    deferKey = false; defs.nightOn = deferred();
    const nOnP = h.$('nightOnBtn').click(); await h.flushMicrotasks();
    checkEq('[CONCURRENCY-028] night_on locks sibling #nightOffBtn while in-flight', true, h.$('nightOffBtn').disabled);
    await h.$('nightOffBtn').click(); await h.flushMicrotasks();
    defs.nightOn.resolve(makeJsonResponse(200, { ok: true, state: { nightActive: true, nightMode: 'ON' } })); await nOnP; await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] locked sibling night_off blocked until night_on settles cleanly at ON', 'true', h.$('nightOnBtn').getAttribute('aria-pressed'));
    await h.$('nightOffBtn').click(); await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] subsequent night_off succeeds after night_on unlock', 'true', h.$('nightOffBtn').getAttribute('aria-pressed'));
    defs.wpList = deferred(); const slowWpP = h.$('wpListRefreshBtn').click(); await h.flushMicrotasks();
    const slowWpDef = defs.wpList; defs.wpList = null;
    await Array.from(h.$('wpListBox').children[0].children).find(c => c.classList.contains('wp-del')).click();
    await h.createdElements.filter(e => e.id === 'wpDeleteConfirmBtn').pop().click(); await h.flushMicrotasks();
    slowWpDef.resolve(makeJsonResponse(200, { ok: true, wallpapers: [{ name: 'a.jpg', sizeBytes: 100 }, { name: 'b.jpg', sizeBytes: 100 }] }));
    await slowWpP; await h.flushMicrotasks();
    check('[CONCURRENCY-008] stale GET /api/wallpapers does not resurrect deleted a.jpg', !h.$('wpListBox').textContent.includes('a.jpg'));
    defs.text = deferred(); h.fetchCalls.length = 0;
    h.$('textInput').value = 'first'; const pTxt = h.$('sendTextBtn').click(); await h.flushMicrotasks();
    const pEnter = h.$('pasteEnterBtn').click(); await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] pasteInFlight blocks duplicate pasteEnterBtn click', 1, h.fetchCalls.filter(c => c.url === '/api/text').length);
    h.$('textInput').value = 'typed_mid'; defs.text.resolve(makeJsonResponse(200, { ok: true, result: 'pasted' }));
    await pTxt; await pEnter; await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] textInput edited mid-flight preserved', 'typed_mid', h.$('textInput').value);
    defs.url = deferred(); h.$('urlIn').value = 'https://example.com/1';
    const pUrl = h.$('openUrlBtn').click(); await h.flushMicrotasks();
    h.$('urlIn').value = 'https://example.com/2'; defs.url.resolve(makeJsonResponse(200, { ok: true, result: 'url_opened' }));
    await pUrl; await h.flushMicrotasks();
    checkEq('[CONCURRENCY-008] urlIn edited mid-flight preserved', 'https://example.com/2', h.$('urlIn').value);
    // [R3] Slow GET /api/status started BEFORE fast completed mutations (all *InFlight==0) MUST NOT revert any confirmed control or rollback state
    let slowStDef = null, failMut = false;
    const baseSt = (ov = {}) => sampleValidStatus(Object.assign({
      bridgeAvailable: true, volume: { level: 9, max: 15, muted: false }, activeDisplayFps: 60,
      nightActive: false, nightMode: 'OFF', nightLabel: 'Выкл', sleepActive: false, sleepRemainingSec: 0, sleepBadge: '',
      sleepHdmiOff: false, wallpaperLocked: false, wallpaperSource: 'ALL', clockStyle: 'THIN',
      weatherCity: 'Казань', wolMac: 'AA:BB:CC:DD:EE:FF', wolConfigured: true, wolName: 'PC', nightStart: 22, nightEnd: 7,
      nowPlaying: { active: true, playing: false, title: 'T', artist: 'A' }
    }, ov));
    const hSlow = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return slowStDef ? await slowStDef.promise : makeJsonResponse(200, baseSt());
      if (failMut) return makeJsonResponse(503, { ok: false, error: 'service_unavailable' });
      if (c.url === '/api/action') {
        const b = JSON.parse(c.body);
        if (b.action === 'volume_set') return makeJsonResponse(200, { ok: true, state: { volume: { level: b.level, max: 15, muted: false } } });
        if (b.action === 'volume_step') return makeJsonResponse(200, { ok: true, state: { volume: { level: 14, max: 15, muted: false } } });
        if (b.action === 'volume_mute') return makeJsonResponse(200, { ok: true, result: 'volume_muted' });
        if (b.action === 'afr') return makeJsonResponse(200, { ok: true, state: { activeDisplayFps: b.fps } });
        if (b.action === 'night_on') return makeJsonResponse(200, { ok: true, state: { nightActive: true, nightMode: 'ON', nightLabel: 'Вкл (ручной)' } });
        if (b.action === 'sleep_timer') return makeJsonResponse(200, { ok: true, state: { sleepActive: true, sleepRemainingSec: 3600, sleepBadge: '60м' } });
        if (b.action === 'media_play_pause') return makeJsonResponse(200, { ok: true, state: { nowPlaying: { active: true, playing: true, title: 'T', artist: 'A' } } });
      }
      return makeJsonResponse(200, { ok: true, message: 'config_saved' });
    });
    await hSlow.flushMicrotasks();
    slowStDef = deferred(); const slowStP = hSlow.$('refreshBtn').click(); await hSlow.flushMicrotasks();
    hSlow.$('volSlider').value = '13'; hSlow.$('volSlider').dispatchEvent({ type: 'change', target: hSlow.$('volSlider') }); await hSlow.flushMicrotasks();
    await hSlow.$('volUpBtn').click(); await hSlow.$('muteBtn').click(); await hSlow.$('afrRow').children[1].click();
    await hSlow.$('nightOnBtn').click(); hSlow.$('sleepSel').value = '60'; await hSlow.$('sleepBtn').click();
    hSlow.$('sleepHdmiOff').checked = true; hSlow.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hSlow.$('sleepHdmiOff') });
    hSlow.$('wpLockChk').checked = true; hSlow.$('wpLockChk').dispatchEvent({ type: 'change', target: hSlow.$('wpLockChk') });
    hSlow.$('wpSourceSel').value = 'CUSTOM'; hSlow.$('wpSourceSel').dispatchEvent({ type: 'change', target: hSlow.$('wpSourceSel') });
    hSlow.$('clockStyleSel').value = 'BOLD'; hSlow.$('clockStyleSel').dispatchEvent({ type: 'change', target: hSlow.$('clockStyleSel') });
    hSlow.$('cityIn').value = 'Омск'; await hSlow.$('saveCityBtn').click();
    hSlow.$('macIn').value = '11:22:33:44:55:66'; await hSlow.$('saveMacBtn').click();
    hSlow.$('wolNameIn').value = 'Studio'; await hSlow.$('saveWolNameBtn').click();
    hSlow.$('nightStartIn').value = '23'; hSlow.$('nightEndIn').value = '6'; await hSlow.$('saveNightHoursBtn').click();
    await hSlow.allElements.find(e => e.dataset.act === 'media_play_pause').click();
    hSlow.document.activeElement = hSlow.document.body; await hSlow.flushMicrotasks();
    slowStDef.resolve(makeJsonResponse(200, baseSt({
      wolConfigured: false, apps: [{ package: 'com.fresh.only', label: 'FreshOnly', virtual: false }],
      telemetry: { socTempC: 61.5 }, usb: [{ id: 'u1', label: 'Flash1' }]
    })));
    await slowStP; await hSlow.flushMicrotasks(); slowStDef = null;
    check('[CONCURRENCY-008] slow GET /api/status preserves completed volume/mute/afr/night/sleep/wp/clock/settings/media',
      hSlow.$('volVal').textContent === '14/15' && hSlow.$('muteBtn').getAttribute('aria-pressed') === 'true' &&
      hSlow.$('afrRow').children[1].getAttribute('aria-pressed') === 'true' && hSlow.$('nightOnBtn').getAttribute('aria-pressed') === 'true' &&
      hSlow.$('sleepSel').value === '60' && hSlow.$('sleepHdmiOff').checked === true && hSlow.$('wpLockChk').checked === true &&
      hSlow.$('wpSourceSel').value === 'CUSTOM' && hSlow.$('clockStyleSel').value === 'BOLD' && hSlow.$('cityIn').value === 'Омск' &&
      hSlow.$('macIn').value === '11:22:33:44:55:66' && !hSlow.$('wolBtn').classList.contains('is-unconfigured') &&
      hSlow.$('wolNameIn').value === 'Studio' && hSlow.$('wolBtn').textContent.includes('Studio') &&
      hSlow.$('nightStartIn').value === '23' && hSlow.$('nightEndIn').value === '6' && hSlow.$('npBadge').textContent === 'Сейчас играет',
      `vol=${hSlow.$('volVal').textContent} mute=${hSlow.$('muteBtn').getAttribute('aria-pressed')} afr=${hSlow.$('afrRow').children[1].getAttribute('aria-pressed')} night=${hSlow.$('nightOnBtn').getAttribute('aria-pressed')} sleep=${hSlow.$('sleepSel').value} hdmi=${hSlow.$('sleepHdmiOff').checked} lock=${hSlow.$('wpLockChk').checked} src=${hSlow.$('wpSourceSel').value} clk=${hSlow.$('clockStyleSel').value} city=${hSlow.$('cityIn').value} mac=${hSlow.$('macIn').value} wol=${hSlow.$('wolNameIn').value} nh=${hSlow.$('nightStartIn').value}/${hSlow.$('nightEndIn').value} np=${hSlow.$('npBadge').textContent}`);
    check('[CONCURRENCY-008] slow GET /api/status still applies non-mutated apps/telemetry/usb',
      hSlow.$('appsBox').textContent.includes('FreshOnly') && hSlow.$('telHw').textContent.includes('61.5°C') && hSlow.$('usbRow').textContent.includes('Flash1'));
    failMut = true;
    hSlow.$('volSlider').value = '3'; hSlow.$('volSlider').dispatchEvent({ type: 'change', target: hSlow.$('volSlider') });
    hSlow.$('sleepSel').value = '15'; await hSlow.$('sleepBtn').click();
    hSlow.$('sleepHdmiOff').checked = false; hSlow.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hSlow.$('sleepHdmiOff') });
    hSlow.$('wpLockChk').checked = false; hSlow.$('wpLockChk').dispatchEvent({ type: 'change', target: hSlow.$('wpLockChk') });
    hSlow.$('wpSourceSel').value = 'GRADIENT'; hSlow.$('wpSourceSel').dispatchEvent({ type: 'change', target: hSlow.$('wpSourceSel') });
    hSlow.$('clockStyleSel').value = 'CLASSIC'; hSlow.$('clockStyleSel').dispatchEvent({ type: 'change', target: hSlow.$('clockStyleSel') });
    await hSlow.flushMicrotasks();
    check('[CONCURRENCY-008] slow GET /api/status did not corrupt rollback state vars',
      String(hSlow.$('volSlider').value) === '14' && hSlow.$('sleepSel').value === '60' && hSlow.$('sleepHdmiOff').checked === true &&
      hSlow.$('wpLockChk').checked === true && hSlow.$('wpSourceSel').value === 'CUSTOM' && hSlow.$('clockStyleSel').value === 'BOLD',
      `vol=${hSlow.$('volSlider').value} sleep=${hSlow.$('sleepSel').value} hdmi=${hSlow.$('sleepHdmiOff').checked} lock=${hSlow.$('wpLockChk').checked} src=${hSlow.$('wpSourceSel').value} clk=${hSlow.$('clockStyleSel').value}`);
    // [R4] P1a/P1b/P1c/P1d: Cross-control actionStateSlice races (sleep_timer vs sleepHdmiOff; volume_set/step vs muteBtn)
    const xDefs = {}; let xHdmiFail = false, xVolFail = false, xMuted = false, xVol = 9;
    const hX = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, baseSt({ sleepHdmiOff: false, volume: { level: 9, max: 15, muted: false } }));
      if (c.url === '/api/config') return xHdmiFail ? makeJsonResponse(503, { ok: false, error: 'service_unavailable' }) : (xDefs.hdmi ? await xDefs.hdmi.promise : makeJsonResponse(200, { ok: true, message: 'config_saved' }));
      if (c.url === '/api/action') {
        const b = JSON.parse(c.body);
        if (b.action === 'sleep_timer') return xDefs.sleep ? await xDefs.sleep.promise : makeJsonResponse(200, { ok: true, result: 'sleep_30m', state: { sleepActive: true, sleepRemainingSec: 1800, sleepBadge: '30м', sleepHdmiOff: false } });
        if (b.action === 'volume_set') { if (xVolFail) return makeJsonResponse(503, { ok: false, error: 'service_unavailable' }); if (xDefs.volSet) return await xDefs.volSet.promise; xVol = b.level; return makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: xVol, max: 15, muted: false } } }); }
        if (b.action === 'volume_step') { if (xDefs.volStep) return await xDefs.volStep.promise; xVol = Math.max(0, Math.min(15, xVol + b.delta)); return makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: xVol, max: 15, muted: false } } }); }
        if (b.action === 'volume_mute') { if (xDefs.mute) return await xDefs.mute.promise; xMuted = !xMuted; return makeJsonResponse(200, { ok: true, result: xMuted ? 'volume_muted' : 'volume_unmuted', state: { volume: { level: xVol, max: 15, muted: xMuted } } }); }
      }
      return makeJsonResponse(200, { ok: true });
    });
    await hX.flushMicrotasks();
    // P1a: in-flight #sleepHdmiOff=true + fast sleep_timer returning {sleepHdmiOff:false}
    xDefs.hdmi = deferred(); hX.$('sleepHdmiOff').checked = true; hX.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hX.$('sleepHdmiOff') });
    hX.$('sleepSel').value = '30'; await hX.$('sleepBtn').click(); await hX.flushMicrotasks();
    checkEq('[CONCURRENCY-008] P1a fast sleep_timer does not uncheck in-flight #sleepHdmiOff', true, hX.$('sleepHdmiOff').checked);
    xDefs.hdmi.resolve(makeJsonResponse(200, { ok: true, message: 'config_saved' })); xDefs.hdmi = null; await hX.flushMicrotasks();
    checkEq('[CONCURRENCY-008] P1a #sleepHdmiOff stays true after /api/config 200 OK', true, hX.$('sleepHdmiOff').checked);
    // P1b: slow sleep_timer started before fast confirmed #sleepHdmiOff=true
    hX.$('sleepHdmiOff').checked = false; hX.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hX.$('sleepHdmiOff') }); await hX.flushMicrotasks();
    xDefs.sleep = deferred(); hX.$('sleepSel').value = '45'; const pSlowSleep = hX.$('sleepBtn').click(); await hX.flushMicrotasks();
    hX.$('sleepHdmiOff').checked = true; hX.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hX.$('sleepHdmiOff') }); await hX.flushMicrotasks();
    xDefs.sleep.resolve(makeJsonResponse(200, { ok: true, result: 'sleep_45m', state: { sleepActive: true, sleepRemainingSec: 2700, sleepBadge: '45м', sleepHdmiOff: false } }));
    await pSlowSleep; await hX.flushMicrotasks(); xDefs.sleep = null;
    checkEq('[CONCURRENCY-008] P1b slow sleep_timer preserves confirmed #sleepHdmiOff=true', true, hX.$('sleepHdmiOff').checked);
    xHdmiFail = true; hX.$('sleepHdmiOff').checked = false; hX.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hX.$('sleepHdmiOff') }); await hX.flushMicrotasks(); xHdmiFail = false;
    checkEq('[CONCURRENCY-008] P1b slow sleep_timer preserves lastSleepHdmiOff=true rollback', true, hX.$('sleepHdmiOff').checked);
    // P1c-1: slow volume_set started before fast confirmed #muteBtn=true
    xDefs.volSet = deferred(); hX.$('volSlider').value = '13'; hX.$('volSlider').dispatchEvent({ type: 'change', target: hX.$('volSlider') }); await hX.flushMicrotasks();
    await hX.$('muteBtn').click(); await hX.flushMicrotasks();
    xVol = 13; xDefs.volSet.resolve(makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: 13, max: 15, muted: false } } })); await hX.flushMicrotasks(); xDefs.volSet = null;
    check('[CONCURRENCY-008] P1c slow volume_set preserves confirmed muteBtn=true & updates vol 13/15', hX.$('muteBtn').getAttribute('aria-pressed') === 'true' && hX.$('volVal').textContent === '13/15', `mute=${hX.$('muteBtn').getAttribute('aria-pressed')} vol=${hX.$('volVal').textContent}`);
    // P1c-2: slow volume_step started before fast confirmed #muteBtn=true
    await hX.$('muteBtn').click(); await hX.flushMicrotasks(); // unmute to false
    xDefs.volStep = deferred(); hX.$('volUpBtn').click(); await hX.flushMicrotasks();
    await hX.$('muteBtn').click(); await hX.flushMicrotasks(); // confirm mute=true
    xVol = 14; xDefs.volStep.resolve(makeJsonResponse(200, { ok: true, result: 'volume_updated', state: { volume: { level: 14, max: 15, muted: false } } })); await hX.flushMicrotasks(); xDefs.volStep = null;
    check('[CONCURRENCY-008] P1c slow volume_step preserves confirmed muteBtn=true & updates vol 14/15', hX.$('muteBtn').getAttribute('aria-pressed') === 'true' && hX.$('volVal').textContent === '14/15', `mute=${hX.$('muteBtn').getAttribute('aria-pressed')} vol=${hX.$('volVal').textContent}`);
    // Non-concurrent server auto-unmute on volume_set still works when no mute race occurred
    hX.$('volSlider').value = '12'; hX.$('volSlider').dispatchEvent({ type: 'change', target: hX.$('volSlider') }); await hX.flushMicrotasks();
    checkEq('[CONCURRENCY-008] non-concurrent volume_set applies server auto-unmute', 'false', hX.$('muteBtn').getAttribute('aria-pressed'));
    // P1d: slow muteBtn started before fast confirmed volume_set(11) preserves vol 11 & lastConfirmedVol
    xDefs.mute = deferred(); const pSlowMute = hX.$('muteBtn').click(); await hX.flushMicrotasks();
    hX.$('volSlider').value = '11'; hX.$('volSlider').dispatchEvent({ type: 'change', target: hX.$('volSlider') }); await hX.flushMicrotasks();
    xDefs.mute.resolve(makeJsonResponse(200, { ok: true, result: 'volume_muted', state: { volume: { level: 12, max: 15, muted: true } } })); await pSlowMute; await hX.flushMicrotasks(); xDefs.mute = null;
    check('[CONCURRENCY-008] P1d slow muteBtn updates mute=true without reverting confirmed vol 11/15', hX.$('muteBtn').getAttribute('aria-pressed') === 'true' && hX.$('volVal').textContent === '11/15', `mute=${hX.$('muteBtn').getAttribute('aria-pressed')} vol=${hX.$('volVal').textContent}`);
    xVolFail = true; hX.$('volSlider').value = '3'; hX.$('volSlider').dispatchEvent({ type: 'change', target: hX.$('volSlider') }); await hX.flushMicrotasks(); xVolFail = false;
    checkEq('[CONCURRENCY-008] P1d slow muteBtn did not corrupt lastConfirmedVol=11 rollback', '11', String(hX.$('volSlider').value));
    // [Case 3a] Overlapping loadStatus(): all 16 control-group mutations start BEFORE GET /api/status, confirm 200 OK FIRST (*InFlight==0), then stale GET /api/status resolves
    const ovD = {}; let ovFail = false;
    const hOv = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return ovD.st ? await ovD.st.promise : makeJsonResponse(200, baseSt({ backupUndoAvailable: false, hasBackupUndo: false, uploadedWallpapers: [{ name: 'a.jpg', sizeBytes: 100 }, { name: 'b.jpg', sizeBytes: 100 }] }));
      if (ovFail) return makeJsonResponse(503, { ok: false, error: 'service_unavailable' });
      if (c.url === '/api/action') { const b = JSON.parse(c.body); if (ovD[b.action]) return await ovD[b.action].promise; }
      if (c.url === '/api/config') { const k = Object.keys(JSON.parse(c.body))[0]; if (ovD['cfg_' + k]) return await ovD['cfg_' + k].promise; }
      if (c.url === '/api/backup' && ovD.backup) return await ovD.backup.promise;
      if (c.url === '/api/wallpaper/delete' && ovD.wpDel) return await ovD.wpDel.promise;
      if (c.url === '/api/wallpapers') return makeJsonResponse(200, { ok: true, wallpapers: [{ name: 'b.jpg', sizeBytes: 100 }] });
      return makeJsonResponse(200, { ok: true });
    });
    await hOv.flushMicrotasks();
    for (const k of ['volume_set', 'volume_mute', 'afr', 'night_on', 'sleep_timer', 'media_play_pause', 'cfg_sleepHdmiOff', 'cfg_wallpaperLocked', 'cfg_wallpaperSource', 'cfg_clockStyle', 'cfg_weatherCity', 'cfg_wolMac', 'cfg_wolName', 'cfg_nightStart', 'backup', 'wpDel']) ovD[k] = deferred();
    const bkPld = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } });
    hOv.$('backupFile').files = [{ name: 'ov.json', size: bkPld.length, async text() { return bkPld; } }];
    hOv.$('backupFile').dispatchEvent({ type: 'change', target: hOv.$('backupFile') }); await hOv.flushMicrotasks();
    hOv.createdElements.filter(e => e.id === 'backupConfirmBtn').pop().click(); await hOv.flushMicrotasks();
    await Array.from(hOv.$('wpListBox').children[0].children).find(c => c.classList.contains('wp-del')).click();
    hOv.createdElements.filter(e => e.id === 'wpDeleteConfirmBtn').pop().click(); await hOv.flushMicrotasks();
    hOv.$('volSlider').value = '13'; hOv.$('volSlider').dispatchEvent({ type: 'change', target: hOv.$('volSlider') });
    hOv.$('muteBtn').click(); hOv.$('afrRow').children[1].click(); hOv.$('nightOnBtn').click();
    hOv.$('sleepSel').value = '45'; hOv.$('sleepBtn').click();
    hOv.$('sleepHdmiOff').checked = true; hOv.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hOv.$('sleepHdmiOff') });
    hOv.$('wpLockChk').checked = true; hOv.$('wpLockChk').dispatchEvent({ type: 'change', target: hOv.$('wpLockChk') });
    hOv.$('wpSourceSel').value = 'CUSTOM'; hOv.$('wpSourceSel').dispatchEvent({ type: 'change', target: hOv.$('wpSourceSel') });
    hOv.$('clockStyleSel').value = 'BOLD'; hOv.$('clockStyleSel').dispatchEvent({ type: 'change', target: hOv.$('clockStyleSel') });
    hOv.$('cityIn').value = 'Омск'; hOv.$('saveCityBtn').click();
    hOv.$('macIn').value = '11:22:33:44:55:66'; hOv.$('saveMacBtn').click();
    hOv.$('wolNameIn').value = 'Studio'; hOv.$('saveWolNameBtn').click();
    hOv.$('nightStartIn').value = '23'; hOv.$('nightEndIn').value = '6'; hOv.$('saveNightHoursBtn').click();
    hOv.allElements.find(e => e.dataset.act === 'media_play_pause').click();
    hOv.document.activeElement = hOv.document.body; await hOv.flushMicrotasks();
    ovD.st = deferred(); const ovStP = hOv.$('refreshBtn').click(); await hOv.flushMicrotasks();
    ovD.volume_set.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 13, max: 15, muted: false } } }));
    ovD.volume_mute.resolve(makeJsonResponse(200, { ok: true, result: 'volume_muted', state: { volume: { level: 13, max: 15, muted: true } } }));
    ovD.afr.resolve(makeJsonResponse(200, { ok: true, state: { activeDisplayFps: 24 } }));
    ovD.night_on.resolve(makeJsonResponse(200, { ok: true, state: { nightActive: true, nightMode: 'ON', nightLabel: 'Вкл (ручной)' } }));
    ovD.sleep_timer.resolve(makeJsonResponse(200, { ok: true, state: { sleepActive: true, sleepRemainingSec: 2700, sleepBadge: '45м' } }));
    ovD.media_play_pause.resolve(makeJsonResponse(200, { ok: true, state: { nowPlaying: { active: true, playing: true, title: 'T', artist: 'A' } } }));
    for (const k of ['cfg_sleepHdmiOff', 'cfg_wallpaperLocked', 'cfg_wallpaperSource', 'cfg_clockStyle', 'cfg_weatherCity', 'cfg_wolMac', 'cfg_wolName', 'cfg_nightStart']) ovD[k].resolve(makeJsonResponse(200, { ok: true, message: 'config_saved' }));
    ovD.backup.resolve(makeJsonResponse(200, { ok: true, changed: true, message: 'backup_restored' }));
    ovD.wpDel.resolve(makeJsonResponse(200, { ok: true, message: 'wallpaper_deleted' }));
    await hOv.flushMicrotasks();
    ovD.st.resolve(makeJsonResponse(200, baseSt({ wolConfigured: false, backupUndoAvailable: false, hasBackupUndo: false, uploadedWallpapers: [{ name: 'a.jpg', sizeBytes: 100 }, { name: 'b.jpg', sizeBytes: 100 }] })));
    await ovStP; await hOv.flushMicrotasks(); ovD.st = null;
    check('[CONCURRENCY-008] Case3 overlapping loadStatus preserves all 16 confirmed control groups',
      hOv.$('volVal').textContent === '13/15' && hOv.$('muteBtn').getAttribute('aria-pressed') === 'true' && hOv.$('afrRow').children[1].getAttribute('aria-pressed') === 'true' &&
      hOv.$('nightOnBtn').getAttribute('aria-pressed') === 'true' && hOv.$('sleepSel').value === '45' && hOv.$('sleepHdmiOff').checked === true &&
      hOv.$('wpLockChk').checked === true && hOv.$('wpSourceSel').value === 'CUSTOM' && hOv.$('clockStyleSel').value === 'BOLD' &&
      hOv.$('cityIn').value === 'Омск' && hOv.$('macIn').value === '11:22:33:44:55:66' && !hOv.$('wolBtn').classList.contains('is-unconfigured') &&
      hOv.$('wolNameIn').value === 'Studio' && hOv.$('wolBtn').textContent.includes('Studio') && hOv.$('nightStartIn').value === '23' && hOv.$('nightEndIn').value === '6' &&
      hOv.$('npBadge').textContent === 'Сейчас играет' && !hOv.$('backupUndoRow').classList.contains('hidden') && !hOv.$('wpListBox').textContent.includes('a.jpg'),
      `vol=${hOv.$('volVal').textContent} mute=${hOv.$('muteBtn').getAttribute('aria-pressed')} afr=${hOv.$('afrRow').children[1].getAttribute('aria-pressed')} night=${hOv.$('nightOnBtn').getAttribute('aria-pressed')} sleep=${hOv.$('sleepSel').value} hdmi=${hOv.$('sleepHdmiOff').checked} lock=${hOv.$('wpLockChk').checked} src=${hOv.$('wpSourceSel').value} clk=${hOv.$('clockStyleSel').value} city=${hOv.$('cityIn').value} mac=${hOv.$('macIn').value} wol=${hOv.$('wolNameIn').value} nh=${hOv.$('nightStartIn').value}/${hOv.$('nightEndIn').value} np=${hOv.$('npBadge').textContent} undo=${!hOv.$('backupUndoRow').classList.contains('hidden')} wpA=${hOv.$('wpListBox').textContent.includes('a.jpg')}`);
    ovFail = true;
    hOv.$('volSlider').value = '3'; hOv.$('volSlider').dispatchEvent({ type: 'change', target: hOv.$('volSlider') });
    hOv.$('sleepSel').value = '15'; await hOv.$('sleepBtn').click();
    hOv.$('sleepHdmiOff').checked = false; hOv.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hOv.$('sleepHdmiOff') });
    hOv.$('wpLockChk').checked = false; hOv.$('wpLockChk').dispatchEvent({ type: 'change', target: hOv.$('wpLockChk') });
    hOv.$('wpSourceSel').value = 'GRADIENT'; hOv.$('wpSourceSel').dispatchEvent({ type: 'change', target: hOv.$('wpSourceSel') });
    hOv.$('clockStyleSel').value = 'CLASSIC'; hOv.$('clockStyleSel').dispatchEvent({ type: 'change', target: hOv.$('clockStyleSel') });
    await hOv.flushMicrotasks();
    check('[CONCURRENCY-008] Case3 overlapping loadStatus did not corrupt lastConfirmedVol=13 or rollback vars',
      String(hOv.$('volSlider').value) === '13' && hOv.$('sleepSel').value === '45' && hOv.$('sleepHdmiOff').checked === true &&
      hOv.$('wpLockChk').checked === true && hOv.$('wpSourceSel').value === 'CUSTOM' && hOv.$('clockStyleSel').value === 'BOLD');
    ovFail = false;
    ovD.volume_set = deferred(); hOv.$('volSlider').value = '10'; hOv.$('volSlider').dispatchEvent({ type: 'input', target: hOv.$('volSlider') });
    ovD.st = deferred(); const ovVolTP = hOv.$('refreshBtn').click(); await hOv.flushMicrotasks();
    hOv.timers.fireAll(t => t.ms === 180); await hOv.flushMicrotasks();
    ovD.volume_set.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 10, max: 15, muted: false } } })); await hOv.flushMicrotasks(); ovD.volume_set = null;
    ovD.st.resolve(makeJsonResponse(200, baseSt({ volume: { level: 9, max: 15, muted: false } }))); await ovVolTP; await hOv.flushMicrotasks(); ovD.st = null;
    checkEq('[CONCURRENCY-008] Case3 overlapping loadStatus started during volTimer preserves confirmed 10/15', '10/15', hOv.$('volVal').textContent);
    ovD.volume_step = deferred(); hOv.$('volUpBtn').click(); await hOv.flushMicrotasks();
    ovD.st = deferred(); const ovStepP = hOv.$('refreshBtn').click(); await hOv.flushMicrotasks();
    ovD.volume_step.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 11, max: 15, muted: false } } })); await hOv.flushMicrotasks(); ovD.volume_step = null;
    ovD.st.resolve(makeJsonResponse(200, baseSt({ volume: { level: 9, max: 15, muted: false } }))); await ovStepP; await hOv.flushMicrotasks(); ovD.st = null;
    checkEq('[CONCURRENCY-008] Case3 overlapping loadStatus started during volStepBusy preserves confirmed 11/15', '11/15', hOv.$('volVal').textContent);
    // [Case 3b] Overlapping cross-control actionStateSlice races (first finishes 200 OK before overlapping second resolves with stale sibling state)
    const xoD = {}; let xoVolFail = false, xoHdmiFail = false;
    const hXO = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, baseSt({ sleepHdmiOff: false, volume: { level: 9, max: 15, muted: false }, activeDisplayFps: 60 }));
      if (c.url === '/api/config') return xoHdmiFail ? makeJsonResponse(503, { ok: false, error: 'service_unavailable' }) : (xoD.hdmi ? await xoD.hdmi.promise : makeJsonResponse(200, { ok: true }));
      if (c.url === '/api/action') {
        const b = JSON.parse(c.body);
        if (b.action === 'volume_set' && xoVolFail) return makeJsonResponse(503, { ok: false, error: 'service_unavailable' });
        if (xoD[b.action]) return await xoD[b.action].promise;
      }
      return makeJsonResponse(200, { ok: true });
    });
    await hXO.flushMicrotasks();
    xoD.volume_set = deferred(); hXO.$('volSlider').value = '13'; hXO.$('volSlider').dispatchEvent({ type: 'change', target: hXO.$('volSlider') }); await hXO.flushMicrotasks();
    xoD.volume_mute = deferred(); const pXoM1 = hXO.$('muteBtn').click(); await hXO.flushMicrotasks();
    xoD.volume_set.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 13, max: 15, muted: false } } })); await hXO.flushMicrotasks(); xoD.volume_set = null;
    xoD.volume_mute.resolve(makeJsonResponse(200, { ok: true, result: 'volume_muted', state: { volume: { level: 9, max: 15, muted: true } } })); await pXoM1; await hXO.flushMicrotasks(); xoD.volume_mute = null;
    xoVolFail = true; hXO.$('volSlider').value = '2'; hXO.$('volSlider').dispatchEvent({ type: 'change', target: hXO.$('volSlider') }); await hXO.flushMicrotasks(); xoVolFail = false;
    check('[CONCURRENCY-008] Case3 volume_set(13)->volume_mute preserves vol 13/15, lastConfirmedVol=13 & mute=true', hXO.$('volVal').textContent === '13/15' && String(hXO.$('volSlider').value) === '13' && hXO.$('muteBtn').getAttribute('aria-pressed') === 'true');
    xoD.volume_mute = deferred(); const pXoM2 = hXO.$('muteBtn').click(); await hXO.flushMicrotasks();
    xoD.volume_set = deferred(); hXO.$('volSlider').value = '11'; hXO.$('volSlider').dispatchEvent({ type: 'change', target: hXO.$('volSlider') }); await hXO.flushMicrotasks();
    xoD.volume_mute.resolve(makeJsonResponse(200, { ok: true, result: 'volume_unmuted', state: { volume: { level: 13, max: 15, muted: false } } })); await pXoM2; await hXO.flushMicrotasks(); xoD.volume_mute = null;
    xoD.volume_set.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 11, max: 15, muted: true } } })); await hXO.flushMicrotasks(); xoD.volume_set = null;
    check('[CONCURRENCY-008] Case3 volume_mute(unmute)->volume_set(11) preserves mute=false & vol 11/15', hXO.$('muteBtn').getAttribute('aria-pressed') === 'false' && hXO.$('volVal').textContent === '11/15');
    xoD.sleep_timer = deferred(); hXO.$('sleepSel').value = '45'; const pXoSlp = hXO.$('sleepBtn').click(); await hXO.flushMicrotasks();
    xoD.afr = deferred(); const pXoAfr = hXO.$('afrRow').children[1].click(); await hXO.flushMicrotasks();
    xoD.sleep_timer.resolve(makeJsonResponse(200, { ok: true, state: { sleepActive: true, sleepRemainingSec: 2700, sleepBadge: '45м' } })); await pXoSlp; await hXO.flushMicrotasks(); xoD.sleep_timer = null;
    xoD.afr.resolve(makeJsonResponse(200, { ok: true, state: { activeDisplayFps: 24, sleepActive: false, sleepRemainingSec: 0, sleepBadge: '' } })); await pXoAfr; await hXO.flushMicrotasks(); xoD.afr = null;
    check('[CONCURRENCY-008] Case3 sleep_timer(45)->afr(24Hz) preserves sleepSel=45 & afr 24Hz', hXO.$('sleepSel').value === '45' && hXO.$('afrRow').children[1].getAttribute('aria-pressed') === 'true');
    xoD.hdmi = deferred(); hXO.$('sleepHdmiOff').checked = true; hXO.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hXO.$('sleepHdmiOff') }); await hXO.flushMicrotasks();
    xoD.sleep_timer = deferred(); hXO.$('sleepSel').value = '30'; const pXoSlp2 = hXO.$('sleepBtn').click(); await hXO.flushMicrotasks();
    xoD.hdmi.resolve(makeJsonResponse(200, { ok: true })); await hXO.flushMicrotasks(); xoD.hdmi = null;
    xoD.sleep_timer.resolve(makeJsonResponse(200, { ok: true, state: { sleepActive: true, sleepRemainingSec: 1800, sleepHdmiOff: false } })); await pXoSlp2; await hXO.flushMicrotasks(); xoD.sleep_timer = null;
    xoHdmiFail = true; hXO.$('sleepHdmiOff').checked = false; hXO.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hXO.$('sleepHdmiOff') }); await hXO.flushMicrotasks(); xoHdmiFail = false;
    check('[CONCURRENCY-008] Case3 sleepHdmi=true->sleep_timer(30) preserves sleepHdmiOff=true & rollback', hXO.$('sleepHdmiOff').checked === true && hXO.$('sleepSel').value === '30');
    xoD.hdmi = deferred(); hXO.$('sleepHdmiOff').checked = false; hXO.$('sleepHdmiOff').dispatchEvent({ type: 'change', target: hXO.$('sleepHdmiOff') }); await hXO.flushMicrotasks();
    xoD.afr = deferred(); const pXoAfr2 = hXO.$('afrRow').children[2].click(); await hXO.flushMicrotasks();
    xoD.hdmi.resolve(makeJsonResponse(200, { ok: true })); await hXO.flushMicrotasks(); xoD.hdmi = null;
    xoD.afr.resolve(makeJsonResponse(200, { ok: true, state: { activeDisplayFps: 60, sleepHdmiOff: true } })); await pXoAfr2; await hXO.flushMicrotasks(); xoD.afr = null;
    check('[CONCURRENCY-008] Case3 sleepHdmi=false->afr(60Hz) preserves sleepHdmiOff=false via snap.sleepHdmi=-1', hXO.$('sleepHdmiOff').checked === false && hXO.$('afrRow').children[2].getAttribute('aria-pressed') === 'true');
    xoD.volume_mute = deferred(); const pXoM3 = hXO.$('muteBtn').click(); await hXO.flushMicrotasks();
    xoD.volume_mute.resolve(makeJsonResponse(200, { ok: true, result: 'volume_muted', state: { volume: { level: 11, max: 15, muted: true } } })); await pXoM3; await hXO.flushMicrotasks(); xoD.volume_mute = null;
    xoD.volume_set = deferred(); hXO.$('volSlider').value = '14'; hXO.$('volSlider').dispatchEvent({ type: 'change', target: hXO.$('volSlider') }); await hXO.flushMicrotasks();
    xoD.afr = deferred(); const pXoAfr3 = hXO.$('afrRow').children[1].click(); await hXO.flushMicrotasks();
    xoD.volume_set.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 14, max: 15, muted: false } } })); await hXO.flushMicrotasks(); xoD.volume_set = null;
    xoD.afr.resolve(makeJsonResponse(200, { ok: true, state: { activeDisplayFps: 24, volume: { level: 11, max: 15, muted: true } } })); await pXoAfr3; await hXO.flushMicrotasks(); xoD.afr = null;
    check('[CONCURRENCY-008] Case3 volume_set(14) auto-unmute->afr(24Hz) preserves vol 14/15 & mute=false', hXO.$('volVal').textContent === '14/15' && hXO.$('muteBtn').getAttribute('aria-pressed') === 'false');
  },

  async 'CONCURRENCY-009'({ html, scriptSrc, check, checkEq }) {
    const signals = {}; let stall = false;
    const h = mkAuth(html, scriptSrc, async c => {
      if (!stall && c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      signals[c.url] = c.signal; return await abortPromise(c.signal);
    });
    await h.flushMicrotasks();
    checkEq('[CONCURRENCY-009] API fetches pass cache:"no-store"', 'no-store', h.fetchCalls[0] && h.fetchCalls[0].cache);
    stall = true; h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    h.document.visibilityState = 'hidden'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    checkEq('[CONCURRENCY-009] visibilitychange hidden aborts in-flight lite poll', true, !!(signals['/api/status?scope=lite'] && signals['/api/status?scope=lite'].aborted));
    check('[CONCURRENCY-009] client-aborted lite poll does not show #offlineBanner', h.$('offlineBanner').classList.contains('hidden'));
    h.document.visibilityState = 'visible';
    const jpg64 = padBytes([0xFF, 0xD8, 0xFF, 0xE0], 64);
    h.$('wpFile').files = [{ name: 'a.jpg', size: 64, async arrayBuffer() { return jpg64; } }]; h.$('cityIn').value = 'Омск';
    h.$('shotBtn').click(); h.$('wpUploadBtn').click(); h.$('saveCityBtn').click(); h.$('refreshBtn').click(); await h.flushMicrotasks();
    await h.$('logoutBtn').click(); await h.flushMicrotasks();
    check('[CONCURRENCY-009] logout aborts all in-flight controllers', ['/api/screenshot', '/api/wallpaper', '/api/config', '/api/status'].every(u => signals[u] && signals[u].aborted));
    check('[CONCURRENCY-009] resetToLogin clears busy/disabled locks on controls', !h.$('wpUploadBtn').disabled && !h.$('wpFile').disabled && !h.$('shotBtn').disabled && !h.$('saveCityBtn').disabled && h.$('wpUploadBtn').textContent === 'Загрузить');
    stall = false; h.$('pinInput').value = '739104'; await h.$('pinBtn').click(); await h.flushMicrotasks();
    check('[CONCURRENCY-009] immediate re-login starts responsive', !h.$('appWrap').classList.contains('hidden') && !h.$('saveCityBtn').disabled && !h.$('shotBtn').disabled);
  },

  async 'CONCURRENCY-010'({ html, scriptSrc, check, checkEq }) {
    const runAdopt = async trigger => {
      let phase = 'init'; const sigs = [];
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '111111' },
        fetchHandler: async c => {
          if (phase === 'init' && c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
          if (phase === 'stall' && c.headers['X-Auth-Token'] === '111111') {
            if (trigger === '401' && c.url === '/api/action' && JSON.parse(c.body).action === 'night_toggle') return makeJsonResponse(401, { ok: false, error: 'unauthorized' });
            sigs.push(c.signal); return await abortPromise(c.signal);
          }
          return makeJsonResponse(200, c.url === '/api/status' ? sampleValidStatus({ bridgeAvailable: true }) : { ok: true, result: 'ok' });
        }
      });
      await h.flushMicrotasks(); phase = 'stall';
      const jpg64 = padBytes([0xFF, 0xD8, 0xFF, 0xE0], 64), dpadUp = h.allElements.find(e => e.dataset.key === '19');
      h.$('textInput').value = 'm1'; h.$('sendTextBtn').click();
      h.$('wpFile').files = [{ name: 'w.jpg', size: 64, async arrayBuffer() { return jpg64; } }]; h.$('wpUploadBtn').click();
      let k2Res = 'PENDING'; dpadUp.click(); dpadUp.click().then(v => { k2Res = v; });
      h.$('volUpBtn').click(); h.timers.fireAll(t => t.ms === 25000);
      if (trigger === 'storage') h.$('nightBtn').click();
      await h.flushMicrotasks();
      h.lsBacking.set('ambient_home_pin_v3', '222222');
      if (trigger === '401') h.$('nightBtn').click();
      else h.window.dispatchEvent({ type: 'storage', key: 'ambient_home_pin_v3', oldValue: '111111', newValue: '222222' });
      await h.flushMicrotasks();
      checkEq(`[CONCURRENCY-010:${trigger}] adopts 222222 & aborts in-flight controllers`, true, h.ssBacking.get('ambient_home_pin_v3') === '222222' && sigs.length >= 5 && sigs.every(s => s && s.aborted));
      checkEq(`[CONCURRENCY-010:${trigger}] queued keyQueue promise resolved false`, false, k2Res);
      check(`[CONCURRENCY-010:${trigger}] all 6 controls unlocked after PIN adopt`, !h.$('sendTextBtn').disabled && !h.$('pasteEnterBtn').disabled && !h.$('wpUploadBtn').disabled && !h.$('wpFile').disabled && !h.$('nightBtn').disabled && h.$('wpUploadBtn').textContent === 'Загрузить');
      h.fetchCalls.length = 0;
      h.$('textInput').value = 'm2'; h.$('sendTextBtn').click(); await h.flushMicrotasks();
      h.$('textInput').value = 'm3'; h.$('pasteEnterBtn').click();
      h.$('wpFile').files = [{ name: 'w2.jpg', size: 64, async arrayBuffer() { return jpg64; } }]; h.$('wpUploadBtn').click();
      h.$('nightBtn').click(); dpadUp.click(); h.$('volUpBtn').click(); h.timers.fireAll(t => t.ms === 25000);
      await h.flushMicrotasks();
      const u2 = new Set(h.fetchCalls.filter(c => c.headers['X-Auth-Token'] === '222222').map(c => c.url));
      check(`[CONCURRENCY-010:${trigger}] all 6 controls + 25s poll work immediately on new PIN`,
        ['/api/text', '/api/wallpaper', '/api/action', '/api/key', '/api/status?scope=lite'].every(u => u2.has(u)) &&
        h.fetchCalls.filter(c => c.url === '/api/text' && c.headers['X-Auth-Token'] === '222222').length === 2 &&
        h.fetchCalls.some(c => c.url === '/api/action' && JSON.parse(c.body).action === 'volume_step' && c.headers['X-Auth-Token'] === '222222'));
      return h;
    };
    const h401 = await runAdopt('401');
    checkEq('[CONCURRENCY-010] stale 401 preserves newer localStorage PIN 222222', '222222', h401.lsBacking.get('ambient_home_pin_v3'));
    await runAdopt('storage');
    h401.lsBacking.delete('ambient_home_pin_v3');
    h401.window.dispatchEvent({ type: 'storage', key: 'ambient_home_pin_v3', oldValue: '222222', newValue: null });
    await h401.flushMicrotasks();
    check('[CONCURRENCY-010] storage event null signs out sibling tab', h401.$('appWrap').classList.contains('hidden') && !h401.$('loginCard').classList.contains('hidden'));
  },

  async 'PERF-001'({ html, scriptSrc, check, checkEq }) {
    const bigApps = Array.from({ length: 200 }, (_, i) => ({ package: `com.app.n${i}`, label: `App ${i}`, virtual: false, pinned: i < 10, hidden: i >= 190 }));
    const h = mkAuth(html, scriptSrc, async () => makeJsonResponse(200, sampleValidStatus({ apps: bigApps.slice(0, 190), allApps: bigApps })));
    await h.flushMicrotasks();
    checkEq('[PERF-001] hidden #dockEditor builds 0 child nodes during loadStatus()', 0, h.$('dockEditor').children.length);
    const renderDockSrc = (scriptSrc.match(/function renderDockEditor[\s\S]*?\n  \}/) || [''])[0];
    check('[PERF-001] renderDockEditor uses O(N) counters (no grp.indexOf)', !/\.indexOf\(/.test(renderDockSrc));
    await h.$('toggleDockEdit').click();
    const dockRows = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
    checkEq('[PERF-001] opening #dockEditor lazily renders all 200 rows', 200, dockRows.length);
    checkEq('[PERF-001] O(N) partition boundary row 0 & row 9', true, dockRows[0].children[2].disabled && !dockRows[0].children[3].disabled && !dockRows[9].children[2].disabled && dockRows[9].children[3].disabled);
    await h.$('toggleDockEdit').click();
    const createdBefore = h.createdElements.length;
    for (const q of ['a', 'ap', 'app', 'app 1', 'app 19']) {
      h.$('appSearch').value = q; h.$('appSearch').dispatchEvent({ type: 'input', target: h.$('appSearch') });
    }
    const delta = h.createdElements.length - createdBefore;
    check('[PERF-001] 5 rapid #appSearch keystrokes create <= 4 DOM nodes', delta <= 4, `delta=${delta}`);
    checkEq('[PERF-001] #appSearch match count for "app 19"', 1, h.$('appsBox').children.length);
  },

  async 'PROTO-010'({ html, scriptSrc, checkEq }) {
    const h = mkAuth(html, scriptSrc, async c => c.url === '/api/status' ? makeJsonResponse(200, sampleValidStatus()) : makeJsonResponse(200, { ok: true, result: 'url_opened' }));
    await h.flushMicrotasks();
    h.fetchCalls.length = 0;
    for (const bad of [
      'http://0x7f.0.0.1/a', 'http://0x7f000001/a', 'http://127.0.0.0x1/a', 'http://127.0.0.0x/a',
      'http://010.0.0.1/a', 'http://2130706433/a', 'http://127.1/a',
      'http://0x7f\u30020\u30020\u30021/a', 'http://0177\uff0e0\uff0e0\uff0e1/a',
      'http://\uff10\uff58\uff17\uff46.\uff10.\uff10.\uff11/a',
      'http://\uff12\uff11\uff13\uff10\uff17\uff10\uff16\uff14\uff13\uff13/a', 'http://127\u30021/a'
    ]) {
      h.$('urlIn').value = bad; await h.$('openUrlBtn').click();
    }
    checkEq('[PROTO-010] hex/bare-0x/octal/decimal/short/UTS46 IPv4 rejected (0 fetches)', 0, h.fetchCalls.length);
    h.$('urlIn').value = 'https://пример.рф/watch'; await h.$('openUrlBtn').click(); await h.flushMicrotasks();
    checkEq('[PROTO-010] Cyrillic IDN normalized to Punycode href', 'https://xn--e1afmkfd.xn--p1ai/watch', h.fetchCalls[0] && JSON.parse(h.fetchCalls[0].body).url);
    h.fetchCalls.length = 0;
    h.$('urlIn').value = 'http://127.0.0.1/a'; await h.$('openUrlBtn').click(); await h.flushMicrotasks();
    checkEq('[PROTO-010] canonical IPv4 allowed', 'http://127.0.0.1/a', h.fetchCalls[0] && JSON.parse(h.fetchCalls[0].body).url);
    h.fetchCalls.length = 0;
    h.$('urlIn').value = 'https://example.com/a<b"c'; await h.$('openUrlBtn').click(); await h.flushMicrotasks();
    checkEq('[PROTO-010] unsafe chars canonicalized via URL.href', 'https://example.com/a%3Cb%22c', h.fetchCalls[0] && JSON.parse(h.fetchCalls[0].body).url);
  },

  async 'PROTO-011'({ html, scriptSrc, check, checkEq }) {
    const probeSrc = scriptSrc.replace(/\}\)\(\);\s*$/, '\n  window.__parseRA = parseRetryAfter;\n})();');
    let liteResp = makeJsonResponse(429, { ok: false, error: 'rate_limited' }, { 'Retry-After': '45' });
    let shotResp = makeJsonResponse(429, { ok: false, error: 'screenshot_rate_limited' }, { 'Retry-After': '7' });
    let actResp = makeJsonResponse(503, { ok: false, error: 'service_unavailable' }, { 'Retry-After': '12' });
    const h = createHarness(html, probeSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => c.url === '/api/status' ? makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }))
        : (c.url === '/api/status?scope=lite' ? liteResp : (c.url === '/api/screenshot' ? shotResp : actResp))
    });
    await h.flushMicrotasks();
    const mkRes = v => ({ headers: { get: () => v } });
    const parsedFut = h.window.__parseRA(mkRes(new Date(Date.now() + 45000).toUTCString()));
    check('[PROTO-011] parseRetryAfter parses RFC 9110 future HTTP-date (~45s)', parsedFut >= 42 && parsedFut <= 47, `got=${parsedFut}`);
    checkEq('[PROTO-011] parseRetryAfter rejects past HTTP-date -> 0', 0, h.window.__parseRA(mkRes(new Date(Date.now() - 10000).toUTCString())));
    await h.$('nightBtn').click(); await h.flushMicrotasks();
    check('[PROTO-011] 503 Retry-After: 12 shown in toast', h.$('toast').textContent.includes('12 секунд'), h.$('toast').textContent);
    await h.$('shotBtn').click(); await h.flushMicrotasks();
    check('[PROTO-011] screenshot_rate_limited Retry-After: 7 shown in toast', h.$('toast').textContent.includes('7 секунд'), h.$('toast').textContent);
    h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    check('[PROTO-011] background lite poll 429 schedules delay >= 45000ms', h.timers.list().some(t => t.ms >= 45000));
    actResp = makeJsonResponse(200, { ok: true, message: 'reboot_sent' });
    liteResp = makeJsonResponse(429, { ok: false, error: 'rate_limited' }, { 'Retry-After': '12' });
    await h.$('rebootBtn').click(); await h.createdElements.filter(e => e.id === 'rebootConfirmBtn').pop().click(); await h.flushMicrotasks();
    h.timers.fireAll(t => t.ms === 5000); await h.flushMicrotasks();
    check('[PROTO-011] reboot poll 429 schedules delay >= 12000ms (not 3000ms)', h.timers.list().some(t => t.ms >= 12000 && t.ms < 25000) && !h.timers.list().some(t => t.ms === 3000));
    liteResp = makeJsonResponse(200, { ok: true });
    h.timers.fireAll(t => (t.ms >= 12000 && t.ms < 25000) || t.ms === 3000); await h.flushMicrotasks();
    check('[PROTO-011] reboot poll 429 did NOT mark offline', !h.$('rebootBanner').classList.contains('hidden'));
    const hLock = createHarness(html, scriptSrc, { fetchHandler: async () => makeJsonResponse(429, { ok: false, error: 'rate_limited' }, { 'Retry-After': '10' }) });
    hLock.$('pinInput').value = '739104'; await hLock.$('pinBtn').click(); await hLock.flushMicrotasks();
    hLock.fetchCalls.length = 0;
    checkEq('[PROTO-011] #pinBtn disabled during active 429 lockout', true, hLock.$('pinBtn').disabled);
    await hLock.$('pinBtn').click(); if (typeof hLock.$('pinBtn').onclick === 'function') await hLock.$('pinBtn').onclick();
    await hLock.flushMicrotasks();
    checkEq('[PROTO-011] #pinBtn sends 0 fetches while 429 lockout active', 0, hLock.fetchCalls.length);
  },

  async 'SEC-008'({ html, scriptSrc, check, checkEq }) {
    const h = mkAuth(html, scriptSrc, async c => c.url === '/api/status' ? makeJsonResponse(200, sampleValidStatus()) : makeJsonResponse(200, { ok: true, result: 'pasted' }),
      { initialStorage: { ambient_home_recent_q_v1: JSON.stringify(['legacy_secret']) } });
    await h.flushMicrotasks();
    h.$('textInput').value = 'WifiPass2026!'; await h.$('sendTextBtn').click(); await h.flushMicrotasks();
    check('[SEC-008] recent paste stored in sessionStorage (NOT localStorage)',
      (h.ssBacking.get('ambient_home_recent_q_v1') || '').includes('WifiPass2026!') && !h.lsBacking.has('ambient_home_recent_q_v1'));
    check('[SEC-008] #clearRecentBtn visible when history present', !!(h.$('clearRecentBtn') && !h.$('clearRecentBtn').classList.contains('hidden')));
    if (h.$('clearRecentBtn')) {
      await h.$('clearRecentBtn').click();
      checkEq('[SEC-008] #clearRecentBtn wipes chips & sessionStorage', 0, h.$('recentSearchRow').children.length);
      check('[SEC-008] #clearRecentBtn removes sessionStorage key', !h.ssBacking.has('ambient_home_recent_q_v1'));
    }
    h.$('textInput').value = 'AnotherSecret!'; await h.$('sendTextBtn').click(); await h.flushMicrotasks();
    await h.$('logoutBtn').click();
    check('[SEC-008] Logout wipes recent history from storage & DOM',
      !h.ssBacking.has('ambient_home_recent_q_v1') && !h.lsBacking.has('ambient_home_recent_q_v1') &&
      h.$('recentSearchRow').children.length === 0 && h.$('recentSearchRow').classList.contains('hidden'));
  },

  async 'BUG-064'({ html, scriptSrc, check, checkEq }) {
    const probeSrc = scriptSrc.replace(/\}\)\(\);\s*$/, '\n  window.__trunc = truncateSurrogateSafe;\n})();');
    for (const disableSegmenter of [false, true]) {
      const m = disableSegmenter ? 'fallback' : 'Segmenter';
      const tr = createHarness(html, probeSrc, { disableSegmenter }).window.__trunc;
      const rNfd = tr('A'.repeat(10) + 'и\u0306' + 'е\u0308' + 'Z', 11);
      check(`[BUG-064:${m}] NFD Cyrillic й intact (no bare и)`, rNfd.endsWith('й') || rNfd === 'A'.repeat(10), JSON.stringify(rNfd));
      checkEq(`[BUG-064:${m}] combining acute on а never split`, 'A'.repeat(9), tr('A'.repeat(9) + 'а\u0301Z', 10));
      const rZwj = tr('A'.repeat(8) + '👨\u200D👩\u200D👧\u200D👦Z', 12);
      check(`[BUG-064:${m}] ZWJ family never split or leaves U+200D`, rZwj === 'A'.repeat(8) && !rZwj.includes('\u200D'), JSON.stringify(rZwj));
      checkEq(`[BUG-064:${m}] RI flag 🇷🇺 never leaves orphan 🇷`, 'A'.repeat(8), tr('A'.repeat(8) + '🇷🇺Z', 10));
      checkEq(`[BUG-064:${m}] skin-tone 👍🏽 never stripped`, 'A'.repeat(8), tr('A'.repeat(8) + '👍🏽Z', 10));
      checkEq(`[BUG-064:${m}] VS16 ❤️ never stripped`, 'A'.repeat(9), tr('A'.repeat(9) + '\u2764\uFE0FZ', 10));
    }
  },

  async 'PROTO-005'({ html, scriptSrc, check, checkEq }) {
    let liteUptime = 86400, rbMode = 'ok', rbDef = null, rbCalls = 0;
    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true, telemetry: Object.assign({}, sampleValidStatus().telemetry, { uptimeSec: 120 }) }));
      if (c.url === '/api/status?scope=lite') {
        rbCalls++;
        if (rbMode === 'abort') return await abortPromise(c.signal);
        if (rbDef === 'DEFER') { rbDef = deferred(); return await rbDef.promise; }
        return makeJsonResponse(200, { ok: true, uptimeSec: liteUptime });
      }
      return makeJsonResponse(200, { ok: true, message: 'reboot_sent' });
    });
    await h.flushMicrotasks();
    h.timers.fireAll(t => t.ms === 25000); await h.flushMicrotasks();
    check('[PROTO-005] scope=lite uptimeSec=86400 updates #telHw Аптайм to 1д 0ч', h.$('telHw').textContent.includes('Аптайм 1д 0ч'), h.$('telHw').textContent);
    await h.$('rebootBtn').click();
    await h.createdElements.filter(e => e.id === 'rebootConfirmBtn').pop().click(); await h.flushMicrotasks();
    rbMode = 'abort'; h.timers.fireAll(t => t.ms === 5000); await h.flushMicrotasks();
    h.document.visibilityState = 'hidden'; h.document.dispatchEvent({ type: 'visibilitychange' }); await h.flushMicrotasks();
    rbMode = 'ok'; h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' });
    h.timers.fireAll(t => t.ms === 1000); await h.flushMicrotasks();
    check('[PROTO-005] visibilitychange(hidden) abort does not falsely set rebootSawOffline', !h.$('rebootBanner').classList.contains('hidden'));
    rbDef = 'DEFER'; h.timers.fireAll(t => t.ms === 3000); await h.flushMicrotasks();
    const r1 = rbDef; rbDef = 'DEFER';
    h.document.visibilityState = 'hidden'; h.document.dispatchEvent({ type: 'visibilitychange' });
    h.document.visibilityState = 'visible'; h.document.dispatchEvent({ type: 'visibilitychange' });
    h.timers.fireAll(t => t.ms === 1000); await h.flushMicrotasks();
    const r2 = rbDef; rbDef = null; const callsAfterR2 = rbCalls;
    if (r1 && r1.reject && r2 && r2.resolve) {
      r1.reject(mkAbortErr()); await h.flushMicrotasks();
      h.document.dispatchEvent({ type: 'visibilitychange' }); h.timers.fireAll(t => t.ms === 1000); await h.flushMicrotasks();
      checkEq('[PROTO-005] stale aborted reboot ping does not clear active rebootPingInFlight', callsAfterR2, rbCalls);
      liteUptime = 200; h.fetchCalls.length = 0;
      r2.resolve(makeJsonResponse(200, { ok: true, uptimeSec: liteUptime })); await h.flushMicrotasks();
      check('[PROTO-005] scheduleRebootPing detects uptimeDropped & hides #rebootBanner', h.$('rebootBanner').classList.contains('hidden'));
      check('[PROTO-005] uptimeDropped triggers immediate full /api/status refresh', h.fetchCalls.some(c => c.url === '/api/status'));
    } else check('[PROTO-005] reboot watch remained active for overlap & uptimeDropped checks', false, 'reboot ping did not arm');
  }
};
