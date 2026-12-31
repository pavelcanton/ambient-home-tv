import vm from 'node:vm';
import {
  createHarness,
  deferred,
  extractScriptFromHtml,
  makeJsonResponse,
  makeRawTextResponse,
  padBytes,
  sampleValidStatus,
  walkTree
} from './web_remote_harness.mjs';

export async function runSecurityAuthControlsSuite({ rawBytes, html, check, checkEq }) {
  // === 1. Static HTML, Encoding, Offline & CSP Hygiene ===
  check('web_remote.html has no UTF-8 BOM', !(rawBytes[0] === 0xEF && rawBytes[1] === 0xBB && rawBytes[2] === 0xBF));
  check('web_remote.html uses LF only (no CRLF)', !html.includes('\r\n'));
  check('starts with <!doctype html>', /^<!doctype html>/i.test(html.trimStart()));
  check('has UTF-8 charset meta', /<meta\s+charset="utf-8">/i.test(html));
  check('has PWA manifest link', /<link\s+rel="manifest"\s+href="\/manifest\.json">/i.test(html));
  check('has SVG favicon link', /<link\s+rel="icon"\s+href="\/icon\.svg"\s+type="image\/svg\+xml">/i.test(html));
  check('has apple-touch-icon link', /<link\s+rel="apple-touch-icon"\s+href="\/apple-touch-icon\.png">/i.test(html));
  check('has mobile-web-app-capable meta', /<meta\s+name="mobile-web-app-capable"\s+content="yes">/i.test(html));
  check('has apple-mobile-web-app-capable meta', /<meta\s+name="apple-mobile-web-app-capable"\s+content="yes">/i.test(html));
  check('has Ambient Home 3.2.2 title & header', /<title>[^<]*Ambient Home 3\.2\.2[^<]*<\/title>/.test(html) && /<h1><span>Ambient Home 3\.2\.2<\/span>/.test(html));
  check('zero external http/https/protocol-relative script/link/img resources', !/<(script|link|img|iframe)\b[^>]+(src|href)\s*=\s*["']?(https?:)?\/\//i.test(html));
  check('heading hierarchy uses h1->h2 with zero h3 skips', !/<h3\b/i.test(html.replace(/<script[\s\S]*?<\/script>/gi, '')));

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
  check('JS has zero window.confirm/confirm() calls', !/\bconfirm\s*\(/.test(scriptSrc));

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
        linkSpeedMbps: 433,
        socTempC: 50.1,
        cpuGov: xssPayloads[1],
        cpuFreqMhz: 1200,
        gpuFreqMhz: 300,
        memAvailMb: 1000,
        memTotalMb: 2000,
        storageAvailMb: 10240,
        storageTotalMb: 20480,
        uptimeSec: 3660,
        torrServeUp: '<script>evil()</script>'
      },
      apps: xssPayloads.map((p, i) => ({
        package: `com.evil.pkg${i}`,
        label: p,
        virtual: false
      })),
      allApps: xssPayloads.map((p, i) => ({
        package: `com.evil.pkg${i}`,
        label: p,
        virtual: false,
        pinned: i === 0,
        hidden: i === 2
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
    const roots = [h.$('appsBox'), h.$('usbRow'), h.$('afrRow'), h.$('telHw'), h.$('dockEditor')].filter(Boolean);
    for (const root of roots) {
      walkTree(root, el => {
        if (['SCRIPT', 'IMG', 'SVG', 'IFRAME', 'OBJECT'].includes(el.tagName)) badTags.push(el.tagName);
        for (const k of el.attributes.keys()) {
          if (/^on/i.test(k)) badAttrs.push(k);
        }
      });
    }
    checkEq('XSS test: zero injected HTML elements created', 0, badTags.length);
    checkEq('XSS test: zero inline event attributes created', 0, badAttrs.length);
    check('XSS test: non-boolean torrServeUp string is NOT rendered as pill', !h.$('telHw').textContent.includes('TorrServe'));
    check('XSS test: cpuGov preserves literal payload safely as textContent', h.$('telHw').textContent.includes(xssPayloads[1]));
    checkEq('XSS test: all 6 XSS apps rendered as safe buttons', 6, h.$('appsBox').children.length);
    checkEq('XSS test: 500-char RTL/Unicode app label preserved literally', xssPayloads[5], h.$('appsBox').children[5].children[0].textContent);
    checkEq('XSS test: info aria-label preserves text safely', 'Сведения о ' + xssPayloads[0], h.$('appsBox').children[0].children[1].getAttribute('aria-label'));
    checkEq('XSS test: kill aria-label preserves text safely', 'Остановить ' + xssPayloads[0], h.$('appsBox').children[0].children[2].getAttribute('aria-label'));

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
    for (let i = 0; i < 16 && h.$('pinBtn').disabled; i++) h.timers.fireAll(t => t.ms === 1000);

    // 403 LAN-only rejection on login screen
    serverMode = '403';
    h.$('pinInput').value = '123456';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    check('403 shows localized LAN-only error (not raw code)', h.$('loginErr').textContent !== 'forbidden' && h.$('loginErr').textContent.length > 10, h.$('loginErr').textContent);

    // 401 wrong PIN on login screen keeps pinInput selected for easy typo fix
    serverMode = '401';
    h.$('pinInput').value = '111111';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    checkEq('401 on login screen preserves pinInput for correction', '111111', h.$('pinInput').value);
    check('401 on login screen selects pinInput text', h.$('pinInput')._selected === true);
    check('401 shows unauthorized message', h.$('loginErr').textContent.includes('PIN'));

    // Valid PIN login succeeds -> stores in sessionStorage by default (NOT localStorage!)
    serverMode = 'ok';
    h.$('pinInput').value = '739104';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    check('valid login hides loginCard', h.$('loginCard').classList.contains('hidden'));
    check('valid login shows appWrap', !h.$('appWrap').classList.contains('hidden'));
    checkEq('valid login persists PIN to sessionStorage by default', '739104', h.ssBacking.get('ambient_home_pin_v3'));
    check('valid login does NOT persist to localStorage when rememberPin unchecked', !h.lsBacking.has('ambient_home_pin_v3'));
    checkEq('status request sent X-Auth-Token', '739104', h.fetchCalls[h.fetchCalls.length - 1].headers['X-Auth-Token']);

    // Network offline error during in-app refresh -> keeps PIN & recovers when online
    serverMode = 'offline';
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    check('offline refresh shows error toast', h.$('toast').textContent.includes('Нет связи с ТВ') && h.$('toast').classList.contains('is-err'), h.$('toast').textContent);
    checkEq('offline error does NOT wipe sessionStorage PIN', '739104', h.ssBacking.get('ambient_home_pin_v3'));
    check('offline error keeps appWrap visible', !h.$('appWrap').classList.contains('hidden'));

    // Network recovery
    serverMode = 'ok';
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    check('network recovery reloads telemetry', h.$('telNet').textContent.includes('Home5G'));

    // Fetch timeout (AbortController) on hanging upload MUST recover & re-enable wpUploadBtn!
    serverMode = 'hang';
    const hangPng = padBytes([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A], 128);
    h.$('wpFile').files = [{
      name: '../../evil_photo.PNG',
      size: 128,
      async arrayBuffer() { return hangPng; }
    }];
    const uploadPromise = h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    checkEq('upload disables wpUploadBtn while in-flight', true, h.$('wpUploadBtn').disabled);
    check('fetch scheduled an abort timeout timer', h.timers.count() > 0);
    h.timers.fireAll(t => t.ms === 30000);
    await uploadPromise;
    await h.flushMicrotasks();
    checkEq('timeout re-enables wpUploadBtn', false, h.$('wpUploadBtn').disabled);
    checkEq('timeout restores wpUploadBtn label', 'Загрузить', h.$('wpUploadBtn').textContent);
    check('timeout shows Russian timeout error', h.$('toast').textContent.includes('время ожидания'), h.$('toast').textContent);

    // Mid-session 401 (e.g., PIN rotated on TV) resets to login, wipes storage, clears pinInput & resets badge
    serverMode = '401';
    const okBtn = h.allElements.find(e => e.dataset.key === '23');
    await okBtn.click();
    await h.flushMicrotasks();
    check('mid-session 401 returns to loginCard', !h.$('loginCard').classList.contains('hidden'));
    check('mid-session 401 hides appWrap', h.$('appWrap').classList.contains('hidden'));
    checkEq('mid-session 401 clears pinInput', '', h.$('pinInput').value);
    checkEq('mid-session 401 resets badge to LAN', 'LAN', h.$('badge').textContent);
    check('mid-session 401 hides active toast', h.$('toast').style.display === 'none');
    check('mid-session 401 wipes sessionStorage & localStorage PIN', !h.ssBacking.has('ambient_home_pin_v3') && !h.lsBacking.has('ambient_home_pin_v3'));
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
    checkEq('bridge=false badge text', 'Базовый режим (без root)', hOff.$('badge').textContent);
    check('bridge=false shows unrootedBanner', !hOff.$('unrootedBanner').classList.contains('hidden'));
    check('bridge=false collapses dpadDetails & rootSysDetails', hOff.$('dpadDetails').open === false && hOff.$('rootSysDetails').open === false);
    check('bridge=false disables modeDpad & modePad tabs', hOff.$('modeDpad').disabled && hOff.$('modePad').disabled);
    check('bridge=false shows dpadLock & pasteLock',
      !hOff.$('dpadLock').classList.contains('hidden') && !hOff.$('pasteLock').classList.contains('hidden'));
    const keyBtnsOff = hOff.allElements.filter(e => e.attributes.has('data-key'));
    checkEq('web_remote.html has all 9 D-pad/nav/search key buttons', 9, keyBtnsOff.length);
    check('bridge=false disables ALL 9 key buttons', keyBtnsOff.every(b => b.disabled === true));
    const bridgeActBtnsOff = hOff.allElements.filter(e => e.attributes.has('data-bridge'));
    checkEq('web_remote.html has 5 bridge-only buttons (pasteEnter/hdmiSleep/wake/shot/reboot)', 5, bridgeActBtnsOff.length);
    check('bridge=false disables all 5 bridge-only buttons', bridgeActBtnsOff.every(b => b.disabled === true));
    checkEq('bridge=false keeps volSlider enabled', false, !!(hOff.$('volSlider') && hOff.$('volSlider').disabled));
    checkEq('bridge=false keeps muteBtn enabled', false, !!(hOff.$('muteBtn') && hOff.$('muteBtn').disabled));
    const mediaBtnsOff = hOff.allElements.filter(e => ['media_prev', 'media_rewind', 'media_play_pause', 'media_ff', 'media_next'].includes(e.dataset.act));
    checkEq('web_remote.html has 5 unrooted media buttons', 5, mediaBtnsOff.length);
    check('bridge=false keeps all 5 media buttons enabled', mediaBtnsOff.every(b => b.disabled === false));
    checkEq('bridge=false keeps textInput & sendTextBtn enabled for clipboard fallback', false, hOff.$('textInput').disabled || hOff.$('sendTextBtn').disabled);
    check('bridge=false hides AFR & USB rows',
      hOff.$('afrRow').classList.contains('hidden') && hOff.$('usbRow').classList.contains('hidden'));
    check('bridge=false omits kill buttons (keeps launch + info on real app)', Array.from(hOff.$('appsBox').children).every(w => !Array.from(w.children).some(c => c.classList.contains('kill'))));

    // 4b. Rooted bridge mode ON: test EVERY control payload & header
    const h = createHarness(html, scriptSrc, {
      initialSessionStorage: { ambient_home_pin_v3: '654321' },
      fetchHandler: async (call) => {
        if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
        return makeJsonResponse(200, { ok: true, message: 'done' });
      }
    });
    await h.flushMicrotasks();
    checkEq('bridge=true badge text', 'Полное управление', h.$('badge').textContent);
    check('bridge=true hides unrootedBanner & opens root details', h.$('unrootedBanner').classList.contains('hidden') && h.$('dpadDetails').open === true);

    // Every single one of the 9 data-key buttons (incl. Search 84)
    const expectedKeys = [19, 21, 23, 22, 20, 4, 3, 82, 84];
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
    check('all 9 expected Android keycodes present in markup', expectedKeys.every(k => actualKeys.includes(k)));

    // Text input (empty shows warn toast & 0 requests; non-empty sent & cleared; Enter key works)
    h.fetchCalls.length = 0;
    h.$('textInput').value = '';
    await h.$('sendTextBtn').click();
    checkEq('empty text input sends 0 requests', 0, h.fetchCalls.length);
    check('empty text input shows helpful warn toast', h.$('toast').textContent.includes('Введите текст') && h.$('toast').classList.contains('is-warn'));
    h.$('textInput').value = 'Привет, 4K кино!';
    h.$('textInput').dispatchEvent({ type: 'keydown', key: 'Enter', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('text Enter POST /api/text', 'POST /api/text', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
    checkEq('text payload exact Cyrillic', 'Привет, 4K кино!', JSON.parse(h.fetchCalls[0].body).text);
    checkEq('textInput cleared after success', '', h.$('textInput').value);

    // Quick + Media action buttons
    const actBtns = h.allElements.filter(e => e.attributes.has('data-act'));
    checkEq('16 data-act action buttons present (incl. media_stop)', 16, actBtns.length);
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

    // App buttons: real app has [launch, info, kill]; virtual WoL has only [launch]! Force-stop uses dark #modalBg (0 confirm()!)
    checkEq('real app has 3 buttons (launch + info + kill)', 3, h.$('appsBox').children[0].children.length);
    checkEq('virtual WoL shortcut has only 1 button (no info/kill)', 1, h.$('appsBox').children[1].children.length);
    h.fetchCalls.length = 0;
    await h.$('appsBox').children[0].children[2].click();
    await h.flushMicrotasks();
    checkEq('force-stop uses 0 window.confirm() calls', 0, h.confirmCalls.length);
    check('force-stop opened dark #modalBg', !h.$('modalBg').classList.contains('hidden'));
    const fsOk = h.createdElements.filter(e => e.id === 'confirmOkBtn').pop();
    await fsOk.click();
    await h.flushMicrotasks();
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
    checkEq('AFR click sends action=afr refreshRateStr/refreshRate/fps=24', JSON.stringify({ action: 'afr', refreshRateStr: '24', refreshRate: 24, fps: 24 }), h.fetchCalls[0].body);

    // USB eject button uses dark #modalBg confirm
    const usbButtons = h.$('usbRow').children;
    checkEq('USB rendered 1 eject button', 1, usbButtons.length);
    h.fetchCalls.length = 0;
    await usbButtons[0].click();
    check('USB eject opened confirm modal (0 immediate fetches)', !h.$('modalBg').classList.contains('hidden') && h.fetchCalls.length === 0);
    const usbOk = h.createdElements.filter(e => e.id === 'confirmOkBtn').pop();
    await usbOk.click();
    await h.flushMicrotasks();
    checkEq('USB confirm sends action=usb_eject volume=public:8,1', JSON.stringify({ action: 'usb_eject', volume: 'public:8,1' }), h.fetchCalls[0].body);

    // Wallpaper upload validation (missing, 0B, >10MB -> 0 requests; valid PNG with traversal filename -> sanitized X-Filename)
    h.fetchCalls.length = 0;
    h.$('wpFile').files = [];
    await h.$('wpUploadBtn').click();
    h.$('wpFile').files = [{ name: 'empty.jpg', size: 0, async arrayBuffer() { return new ArrayBuffer(0); } }];
    await h.$('wpUploadBtn').click();
    h.$('wpFile').files = [{ name: 'huge.jpg', size: 10 * 1024 * 1024 + 1, async arrayBuffer() { return new ArrayBuffer(0); } }];
    await h.$('wpUploadBtn').click();
    checkEq('invalid wallpaper uploads sent 0 requests', 0, h.fetchCalls.length);

    const pngBuf = padBytes([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A], 64);
    h.$('wpFile').files = [{ name: '../../evil/photo.PNG', size: 64, async arrayBuffer() { return pngBuf; } }];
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
        telemetry: { ssid: '', ip: '192.168.50.50', rssi: null, socTempC: 'hot', uptimeSec: -10 },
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
      check('night_toggle toast localized via OK_MAP', h.$('toast').textContent.includes('Ночной режим обновлён') && h.$('toast').classList.contains('is-ok'), h.$('toast').textContent);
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
      checkEq('new session B persisted PIN 222222 in sessionStorage', '222222', h.ssBacking.get('ambient_home_pin_v3'));
      staleAct.resolve(makeJsonResponse(401, { ok: false, error: 'unauthorized' }));
      await actP;
      await h.flushMicrotasks();
      check('stale 401 did NOT kick out session B', !h.$('appWrap').classList.contains('hidden') && h.$('loginCard').classList.contains('hidden'));
      checkEq('stale 401 did NOT wipe session B PIN', '222222', h.ssBacking.get('ambient_home_pin_v3'));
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
      checkEq('login persists verified local v PIN 333333 (not mutated 999999)', '333333', h.ssBacking.get('ambient_home_pin_v3'));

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
      check('AbortError in res.json() yields request_timeout toast', h.$('toast').textContent.includes('Превышено время ожидания ответа ТВ'), h.$('toast').textContent);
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

    // Force-stop modal Cancel aborts cleanly (0 requests, 0 window.confirm)
    h.fetchCalls.length = 0;
    await h.$('appsBox').children[0].children[2].click();
    await h.flushMicrotasks();
    check('force-stop click opens modalBg', !h.$('modalBg').classList.contains('hidden'));
    const fsCancel = h.createdElements.filter(e => e.id === 'confirmCancelBtn').pop();
    await fsCancel.click();
    await h.flushMicrotasks();
    checkEq('force-stop modal cancel sends 0 forcestop requests', 0, h.fetchCalls.length);
    checkEq('force-stop cancel used 0 window.confirm calls', 0, h.confirmCalls.length);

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
      [makeJsonResponse(500, { ok: false, error: 'internal_error' }), 'Внутренняя ошибка'],
      [makeJsonResponse(400, { ok: false, error: 'audio_unavailable' }), 'Управление звуком недоступно']
    ];
    for (const [resp, expectedSub] of statusFallbackChecks) {
      nextResp = resp;
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      check(`error mapping contains '${expectedSub}'`, h.$('toast').textContent.includes(expectedSub) && h.$('toast').classList.contains('is-err'), h.$('toast').textContent);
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
      check(`OK_MAP['${msg}']`, h.$('toast').textContent.includes(expectedRu) && h.$('toast').classList.contains('is-ok'), h.$('toast').textContent);
    }

    // Upload edge cases: extensionless PNG, extensionless 'png' with JPEG, fake WebP/HTML/GIF/PDF .jpg local reject, arrayBuffer() fail, wpFile reset
    nextResp = makeJsonResponse(200, { ok: true, message: 'saved' });
    const pngMagic = padBytes([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00], 64);
    const jpgMagic = padBytes([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10], 64);

    h.fetchCalls.length = 0;
    h.$('wpFile').value = 'C:\\fakepath\\wall';
    h.$('wpFile').files = [{ name: 'extensionless_pic', size: 64, async arrayBuffer() { return pngMagic; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    check('extensionless PNG magic -> .png X-Filename', /^web_\d+\.png$/.test(h.fetchCalls[0].headers['X-Filename']), h.fetchCalls[0].headers['X-Filename']);
    checkEq('successful upload resets wpFile.value', '', h.$('wpFile').value);

    h.fetchCalls.length = 0;
    h.$('wpFile').files = [{ name: 'png', size: 64, async arrayBuffer() { return jpgMagic; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    check('extensionless "png" with JPEG magic -> .jpg', /^web_\d+\.jpg$/.test(h.fetchCalls[0].headers['X-Filename']), h.fetchCalls[0].headers['X-Filename']);

    h.fetchCalls.length = 0;
    h.$('wpFile').files = [{ name: 'png', size: 64, async arrayBuffer() { return new Uint8Array(64).buffer; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    checkEq('[BUG-028] extensionless "png" with zero-byte payload blocked locally (0 fetches)', 0, h.fetchCalls.length);

    // WebP upload acceptance (RIFF+WEBP magic) + saved_switched_all toast
    const webpMagic = padBytes([0x52,0x49,0x46,0x46,0x24,0,0,0,0x57,0x45,0x42,0x50,0x56,0x50,0x38], 64);
    nextResp = makeJsonResponse(200, { ok: true, message: 'saved_switched_all:web_123.webp' });
    h.fetchCalls.length = 0;
    h.$('wpFile').files = [{ name: 'bg.webp', type: 'image/webp', size: 64, async arrayBuffer() { return webpMagic; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    check('valid WebP uploads with .webp X-Filename', h.fetchCalls.length === 1 && /^web_\d+\.webp$/.test(h.fetchCalls[0].headers['X-Filename']), h.fetchCalls[0]?.headers['X-Filename']);
    check('saved_switched_all shows helpful Russian switch toast', h.$('toast').textContent.includes('источник'), h.$('toast').textContent);

    nextResp = makeJsonResponse(200, { ok: true, message: 'saved' });
    h.fetchCalls.length = 0;
    h.$('wpFile').files = [{ name: 'extensionless_webp', size: 64, async arrayBuffer() { return webpMagic; } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    check('extensionless WebP magic -> .webp X-Filename', h.fetchCalls.length === 1 && /^web_\d+\.webp$/.test(h.fetchCalls[0].headers['X-Filename']), h.fetchCalls[0]?.headers['X-Filename']);

    // [R2-03][MUT-047] Local reject fake non-WebP RIFF (WAV), truncated RIFF, fake image/webp, HTML, GIF, PDF (>=72B so <64B never short-circuits) -> 0 fetch calls
    const badFiles = [
      { name: 'fake.webp', type: 'image/webp', size: 72, async arrayBuffer() { return padBytes([], 72); } },
      { name: 'sound.jpg', size: 72, async arrayBuffer() { return padBytes([0x52,0x49,0x46,0x46,0x40,0,0,0,0x57,0x41,0x56,0x45], 72); } },
      { name: 'trunc.webp', size: 72, async arrayBuffer() { return padBytes([0x52,0x49,0x46,0x46,0,0,0,0,0,0,0,0], 72); } },
      { name: 'xss.jpg', size: 72, async arrayBuffer() { return padBytes(new TextEncoder().encode(' <html>bad'), 72); } },
      { name: 'anim.jpg', size: 72, async arrayBuffer() { return padBytes(new TextEncoder().encode('GIF89a'), 72); } },
      { name: 'doc.jpg', size: 72, async arrayBuffer() { return padBytes(new TextEncoder().encode('%PDF-1.4'), 72); } }
    ];
    h.fetchCalls.length = 0;
    for (const bf of badFiles) {
      h.$('wpFile').value = 'C:\\fakepath\\' + bf.name;
      h.$('wpFile').files = [bf];
      await h.$('wpUploadBtn').click();
      await h.flushMicrotasks();
      check(`bad file '${bf.name}' shows invalid_image_magic & clears wpFile`, h.$('toast').textContent.includes('Файл не является корректным JPEG, PNG или WebP') && h.$('wpFile').value === '', h.$('toast').textContent);
    }
    checkEq('all 6 fake image uploads blocked locally (0 fetches)', 0, h.fetchCalls.length);

    // arrayBuffer() rejection recovers button & clears wpFile
    h.$('wpFile').files = [{ name: 'broken.jpg', size: 100, async arrayBuffer() { throw new Error('IO fail'); } }];
    await h.$('wpUploadBtn').click();
    await h.flushMicrotasks();
    check('arrayBuffer() error shows Russian toast', h.$('toast').textContent.includes('Не удалось прочитать файл'), h.$('toast').textContent);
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
    check('wolConfigured=false marks wolBtn unconfigured (clickable to jump to #macIn)', hFlap.$('wolBtn').classList.contains('is-unconfigured') && !hFlap.$('wolBtn').disabled);
    hFlap.fetchCalls.length = 0;
    await hFlap.$('wolBtn').click();
    checkEq('unconfigured wolBtn click sends 0 fetches & focuses #macIn', 0, hFlap.fetchCalls.length);
    check('unconfigured wolBtn click focuses & scrolls #macIn', hFlap.document.activeElement === hFlap.$('macIn') && hFlap.$('macIn')._scrolled);
    checkEq('bridge=true enables dpad OK', false, hFlap.allElements.find(e => e.dataset.key === '23').disabled);

    flapState = sampleValidStatus({ bridgeAvailable: false, nightActive: false, weatherCity: 'Москва' });
    await hFlap.$('refreshBtn').click();
    await hFlap.flushMicrotasks();
    checkEq('flap -> false disables dpad OK', true, hFlap.allElements.find(e => e.dataset.key === '23').disabled);
    checkEq('flap -> false hides kill buttons (keeps launch + info)', 2, hFlap.$('appsBox').children[0].children.length);
    check('flap -> omitted wolConfigured clears is-unconfigured', !hFlap.$('wolBtn').classList.contains('is-unconfigured'));
    checkEq('nightActive=false sets aria-pressed=false', 'false', hFlap.$('nightBtn').getAttribute('aria-pressed'));
    checkEq('unfocused cityIn synced to Москва', 'Москва', hFlap.$('cityIn').value);

    flapState = sampleValidStatus({ bridgeAvailable: true, weatherCity: 'Омск' });
    await hFlap.$('refreshBtn').click();
    await hFlap.flushMicrotasks();
    checkEq('flap -> true re-enables dpad OK', false, hFlap.allElements.find(e => e.dataset.key === '23').disabled);
    checkEq('flap -> true restores kill button (launch + info + kill)', 3, hFlap.$('appsBox').children[0].children.length);
    checkEq('cityIn synced to Омск', 'Омск', hFlap.$('cityIn').value);

    // Static mobile / WCAG 2.2 AA / hygiene assertions
    check('viewport includes viewport-fit=cover', /viewport-fit=cover/.test(html));
    check('CSS uses env(safe-area-inset-bottom', /env\(safe-area-inset-bottom/.test(html));
    check('CSS sets color-scheme:dark', /color-scheme:dark/.test(html));
    check('CSS sets 1rem on input/select (WCAG 1.4.4 scaling & 16px default)', /input,select\{[^}]*font-size:1rem/.test(html));
    check('CSS enforces 2.75rem min-block-size on buttons', /button\{[^}]*min-block-size:2\.75rem/.test(html));
    check('CSS uses responsive rem-aware minmax(min(100%,...rem),1fr) on nav3 & grid2',
      /\.nav3\{[^}]*minmax\(min\(100%,[0-9.]+rem\),1fr\)/.test(html) && /\.grid2\{[^}]*minmax\(min\(100%,[0-9.]+rem\),1fr\)/.test(html));
    check('dead .nav4 rule removed', !/\.nav4\b/.test(html));
    check('CSS defines @media (forced-colors:active)', /@media \(forced-colors:active\)/.test(html));
    check('CSS hides #kbdToggle on coarse touch screens', /@media \(pointer:coarse\)\{[^}]*#kbdToggle/.test(html));
    check('CSS sets pointer-events:none on .toast', /\.toast\{[^}]*pointer-events:none/.test(html));
    check('#textInput has maxlength="2000"', /id="textInput"[^>]*maxlength="2000"/.test(html));
    check('#nightBtn has aria-pressed', /id="nightBtn"[^>]*aria-pressed=/.test(html));
    check('#toast has aria-atomic="true"', /id="toast"[^>]*aria-atomic="true"/.test(html));
    check('#afrRow and #usbRow have role="group" and aria-label',
      /id="afrRow"[^>]*role="group"[^>]*aria-label=/.test(html) &&
      /id="usbRow"[^>]*role="group"[^>]*aria-label=/.test(html));
    check('#wpFile accepts jpeg/png/webp', /id="wpFile"[^>]*accept="image\/jpeg,image\/png,image\/webp"/.test(html));
  }

  // === [R2-03][MUT-048][MUT-050] Retry-After upper clamp 86400 / <=0 rejection & strict 6-digit stored PIN regex ===
  {
    // [R2-03][MUT-048] Real 429 login response with Retry-After: 999999 MUST clamp lockout to 86400s (not 999999s)
    const probeSrc = scriptSrc.replace(/\}\)\(\);\s*$/, '\n  window.__r2ParseRetryAfter = parseRetryAfter;\n})();');
    let retryHdr = '999999';
    const hRa = createHarness(html, probeSrc, {
      fetchHandler: async () => ({
        ok: false,
        status: 429,
        headers: { get(k) { return String(k || '').toLowerCase() === 'retry-after' ? retryHdr : null; } },
        async json() { return { ok: false, error: 'rate_limited' }; }
      })
    });
    hRa.$('pinInput').value = '739104';
    await hRa.$('pinBtn').click();
    await hRa.flushMicrotasks();
    check('[R2-03][MUT-048] 429 Retry-After: 999999 clamps login lockout to 86400s',
      hRa.$('loginErr').textContent.includes('86400') && !hRa.$('loginErr').textContent.includes('999999'),
      hRa.$('loginErr').textContent);

    check('[R2-03][MUT-048] VM probe exposed parseRetryAfter', typeof hRa.window.__r2ParseRetryAfter === 'function');
    if (typeof hRa.window.__r2ParseRetryAfter === 'function') {
      const mkRes = (v) => ({ headers: { get: () => v } });
      checkEq('[R2-03][MUT-048] parseRetryAfter(999999) clamped to 86400', 86400, hRa.window.__r2ParseRetryAfter(mkRes('999999')));
      checkEq('[R2-03][MUT-048] parseRetryAfter(86401) clamped to 86400', 86400, hRa.window.__r2ParseRetryAfter(mkRes('86401')));
      checkEq('[R2-03][MUT-048] parseRetryAfter(86400) exact upper bound', 86400, hRa.window.__r2ParseRetryAfter(mkRes('86400')));
      checkEq('[R2-03][MUT-048] parseRetryAfter(15) preserved', 15, hRa.window.__r2ParseRetryAfter(mkRes('15')));
      checkEq('[R2-03][MUT-048] parseRetryAfter(0) rejected -> 0', 0, hRa.window.__r2ParseRetryAfter(mkRes('0')));
      checkEq('[R2-03][MUT-048] parseRetryAfter(-5) rejected -> 0', 0, hRa.window.__r2ParseRetryAfter(mkRes('-5')));
    }

    // [R2-03][MUT-048] 429 with Retry-After: 0 falls back to default 15s lockout
    retryHdr = '0';
    const hRaZero = createHarness(html, scriptSrc, {
      fetchHandler: async () => ({
        ok: false,
        status: 429,
        headers: { get(k) { return String(k || '').toLowerCase() === 'retry-after' ? retryHdr : null; } },
        async json() { return { ok: false, error: 'rate_limited' }; }
      })
    });
    hRaZero.$('pinInput').value = '739104';
    await hRaZero.$('pinBtn').click();
    await hRaZero.flushMicrotasks();
    check('[R2-03][MUT-048] 429 Retry-After: 0 falls back to 15s lockout',
      hRaZero.$('loginErr').textContent.includes('15 секунд'),
      hRaZero.$('loginErr').textContent);

    // [R2-03][MUT-050] Stored PIN bootstrap strictly requires exact 6 digits (/^\d{6}$/), clearing 5-digit, 7-digit, and non-digit PINs
    const pinProbeSrc = scriptSrc.replace(/\}\)\(\);\s*$/, '\n  window.__r2GetPin = () => pin;\n})();');
    for (const badStored of ['12345', '1234567', '12ab56', '0']) {
      const hSs = createHarness(html, pinProbeSrc, {
        initialSessionStorage: { ambient_home_pin_v3: badStored },
        fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
      });
      await hSs.flushMicrotasks();
      checkEq(`[R2-03][MUT-050] sessionStorage invalid PIN '${badStored}' cleared to empty string`, '', hSs.window.__r2GetPin());
      checkEq(`[R2-03][MUT-050] sessionStorage invalid PIN '${badStored}' sends 0 fetches`, 0, hSs.fetchCalls.length);
      check(`[R2-03][MUT-050] sessionStorage invalid PIN '${badStored}' stays on loginCard`,
        !hSs.$('loginCard').classList.contains('hidden') && hSs.$('appWrap').classList.contains('hidden'));
      await hSs.$('refreshBtn').click();
      await hSs.flushMicrotasks();
      checkEq(`[R2-03][MUT-050] sessionStorage invalid PIN '${badStored}' never leaks into X-Auth-Token`, '', hSs.fetchCalls[0] && hSs.fetchCalls[0].headers['X-Auth-Token']);

      const hLs = createHarness(html, pinProbeSrc, {
        initialStorage: { ambient_home_pin_v3: badStored },
        fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
      });
      await hLs.flushMicrotasks();
      checkEq(`[R2-03][MUT-050] localStorage invalid PIN '${badStored}' cleared to empty string`, '', hLs.window.__r2GetPin());
      checkEq(`[R2-03][MUT-050] localStorage invalid PIN '${badStored}' sends 0 fetches`, 0, hLs.fetchCalls.length);
      checkEq(`[R2-03][MUT-050] localStorage invalid PIN '${badStored}' does not check rememberPin`, false, hLs.$('rememberPin').checked);
    }

    // [W5-8] Mutation-killing probes: PNG magic byte-0/byte-1 AND guard, numeric activeDisplayRefreshRate exact flag,
    // drainVolumeQueue maxSteps bounded step cap, and BroadcastChannel own-tabId self-echo ignore
    const mutProbeSrc = scriptSrc.replace(
      /\}\)\(\);\s*$/,
      '\n  window.__w58Probes = { parseActiveDisplayRate, hasValidPngMagic, getTabId: () => TAB_ID, getPin: () => pin };\n})();'
    );
    const hMut = createHarness(html, mutProbeSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ activeDisplayRefreshRate: 23.976, activeDisplayRefreshRateStr: null, activeDisplayFps: 24 }));
        return makeJsonResponse(200, { ok: true });
      }
    });
    await hMut.flushMicrotasks();
    const w58 = hMut.window.__w58Probes;
    checkEq('[W5-8] parseActiveDisplayRate sets exact=true for numeric activeDisplayRefreshRate (no str)', true, w58.parseActiveDisplayRate({ activeDisplayRefreshRate: 23.976 }).exact);
    checkEq('[W5-8] parseActiveDisplayRate sets exact=false for integer activeDisplayFps only', false, w58.parseActiveDisplayRate({ activeDisplayFps: 24 }).exact);
    checkEq('[W5-8] hasValidPngMagic accepts exact 8-byte PNG header', true, w58.hasValidPngMagic(new Uint8Array([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])));
    checkEq('[W5-8] hasValidPngMagic rejects corrupted byte[0] even when byte[1]==0x50', false, w58.hasValidPngMagic(new Uint8Array([0x00, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])));
    checkEq('[W5-8] hasValidPngMagic rejects corrupted byte[1] even when byte[0]==0x89', false, w58.hasValidPngMagic(new Uint8Array([0x89, 0x00, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])));

    // drainVolumeQueue maxSteps bound: TV advances only +1 per volume_step(+5) so stall guard does not fire,
    // forcing the maxSteps = ceil(20/5)+2 = 6 ceiling to halt the loop deterministically.
    let stepCalls = 0;
    let simVol = 0;
    const hVolCap = createHarness(html, scriptSrc, {
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ volume: { level: 0, max: 20, muted: false } }));
        if (c.url === '/api/action') {
          const b = JSON.parse(c.body || '{}');
          if (b.action === 'volume_step') {
            stepCalls++;
            simVol = Math.min(20, simVol + 1);
            return makeJsonResponse(200, { ok: true, state: { volume: { level: simVol, max: 20, muted: false } } });
          }
        }
        return makeJsonResponse(200, { ok: true });
      }
    });
    await hVolCap.flushMicrotasks();
    for (let i = 0; i < 12; i++) hVolCap.$('volUpBtn').click();
    for (let k = 0; k < 10; k++) await hVolCap.flushMicrotasks();
    check('[W5-8] drainVolumeQueue stops at bounded maxSteps=6 under slow +1/call progress (got ' + stepCalls + ')', stepCalls === 6, 'stepCalls=' + stepCalls);

    // BroadcastChannel own-tabId self-echo must be ignored (foreign tabId still logs out)
    const bcListeners = [];
    class SelfEchoBC {
      constructor() {}
      addEventListener(type, fn) { if (type === 'message') bcListeners.push(fn); }
      postMessage() {}
      close() {}
    }
    const BaseDate = Date;
    class BcDate extends BaseDate {}
    BcDate.__bc = SelfEchoBC;
    const bcSrc = 'const BroadcastChannel = Date.__bc;\n' + mutProbeSrc;
    const hBc = createHarness(html, bcSrc, {
      Date: BcDate,
      initialStorage: { ambient_home_pin_v3: '739104' },
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
    });
    await hBc.flushMicrotasks();
    const ownId = hBc.window.__w58Probes.getTabId();
    for (const fn of bcListeners) fn({ data: { type: 'logout', tabId: ownId, seq: 1 } });
    await hBc.flushMicrotasks();
    checkEq('[W5-8] BroadcastChannel ignores own tabId logout echo (stays logged in)', '739104', hBc.window.__w58Probes.getPin());
    for (const fn of bcListeners) fn({ data: { type: 'logout', tabId: 'foreign_tab_999', seq: 2 } });
    await hBc.flushMicrotasks();
    checkEq('[W5-8] BroadcastChannel honors foreign tabId logout (clears PIN)', '', hBc.window.__w58Probes.getPin());
  }

  return { scriptSrc };
}
