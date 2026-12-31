/**
 * Wave 4.2C2 Web Remote PWA A11y, UX & Quick Wins test suite:
 * UX-006..011, UX-018..021, PROTO-006, QW-UI-01, QW-UI-02, QW-UI-04,
 * QW-UI-05, QW-UI-06, QW-FT-02, QW-FT-03.
 */

import {
  createHarness,
  makeJsonResponse,
  sampleValidStatus
} from './web_remote_harness.mjs';

function deferred() {
  let resolve, reject;
  const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}

function mkAuth(html, scriptSrc, fetchHandler, extra = {}) {
  return createHarness(html, scriptSrc, Object.assign({
    initialStorage: { ambient_home_pin_v3: '654321' },
    fetchHandler
  }, extra));
}

function makeFakeJpegFile(size = 2048, name = 'wall.jpg') {
  const buf = new Uint8Array(size);
  buf[0] = 0xFF; buf[1] = 0xD8; buf[2] = 0xFF; buf[3] = 0xE0;
  return {
    name,
    size,
    type: 'image/jpeg',
    slice(s, e) {
      return { async arrayBuffer() { return buf.slice(s, e).buffer; } };
    },
    async arrayBuffer() { return buf.buffer; }
  };
}

function makeFakeBackupFile(obj, name = 'backup.json') {
  const txt = JSON.stringify(obj);
  return {
    name,
    size: Buffer.byteLength(txt, 'utf8'),
    async text() { return txt; }
  };
}

function parseColor(str) {
  const s = String(str || '').trim();
  let m = /^#([0-9a-f]{6})$/i.exec(s);
  if (m) {
    const n = parseInt(m[1], 16);
    return [(n >> 16) & 255, (n >> 8) & 255, n & 255, 1];
  }
  m = /^rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)(?:\s*,\s*([\d.]+))?\s*\)$/i.exec(s);
  if (m) return [Number(m[1]), Number(m[2]), Number(m[3]), m[4] === undefined ? 1 : Number(m[4])];
  throw new Error('Unsupported color: ' + s);
}

function compositeOver(fg, bg) {
  const a = fg[3];
  return [
    fg[0] * a + bg[0] * (1 - a),
    fg[1] * a + bg[1] * (1 - a),
    fg[2] * a + bg[2] * (1 - a),
    1
  ];
}

function relLuminance(rgb) {
  const ch = rgb.slice(0, 3).map(v => {
    const s = v / 255;
    return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
  });
  return 0.2126 * ch[0] + 0.7152 * ch[1] + 0.0722 * ch[2];
}

function contrastRatio(c1, c2) {
  const l1 = relLuminance(c1);
  const l2 = relLuminance(c2);
  return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
}

function extractCssVars(html, selectorRegex) {
  const m = selectorRegex.exec(html);
  const vars = Object.create(null);
  if (!m) return vars;
  const body = m[1];
  const re = /(--[a-z0-9-]+)\s*:\s*([^;]+)/gi;
  let kv;
  while ((kv = re.exec(body)) !== null) vars[kv[1]] = kv[2].trim();
  return vars;
}

function extractBalancedBlock(html, needle) {
  const start = html.indexOf(needle);
  if (start < 0) return '';
  const open = html.indexOf('{', start);
  if (open < 0) return '';
  let depth = 0;
  for (let i = open; i < html.length; i++) {
    if (html[i] === '{') depth++;
    else if (html[i] === '}') {
      depth--;
      if (depth === 0) return html.slice(open + 1, i);
    }
  }
  return '';
}

function collectDescendants(root, out = []) {
  if (!root || !root.children) return out;
  for (let i = 0; i < root.children.length; i++) {
    const c = root.children[i];
    out.push(c);
    collectDescendants(c, out);
  }
  return out;
}

function makeFakeDateClass(clockRef) {
  const RealDate = Date;
  class FakeDate extends RealDate {
    constructor(...args) {
      if (args.length === 0) super(clockRef.now);
      else super(...args);
    }
    static now() { return clockRef.now; }
  }
  return FakeDate;
}

export const WAVE42C2_CASES = {
  async 'UX-006'({ html, scriptSrc, check, checkEq }) {
    const telHwTag = (/<div[^>]*id="telHw"[^>]*>/i.exec(html) || [''])[0];
    check('[UX-006] #telHw has NO aria-live attribute', !/aria-live/i.test(telHwTag), telHwTag);
    check('[UX-006] persistent visually-hidden #srStatus live region exists',
      /id="srStatus"[^>]*class="sr-only"[^>]*role="status"[^>]*aria-live="polite"/.test(html));
    check('[UX-006] #toast does not toggle aria-live with display:none',
      !/id="toast"[^>]*aria-live=/i.test(html));

    let temp = 55.2;
    let cpuFreq = 1800;
    let balOk = true;
    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        const st = sampleValidStatus({ bridgeAvailable: true, balEligible: balOk });
        st.telemetry.socTempC = temp;
        st.telemetry.cpuFreqMhz = cpuFreq;
        return makeJsonResponse(200, st);
      }
      if (c.url === '/api/status?scope=lite') {
        return makeJsonResponse(200, {
          ok: true,
          socTempC: temp,
          wifiRssi: -58,
          ram: { availMb: 1100, totalMb: 2048 },
          uptimeSec: 7200
        });
      }
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();

    const telHw = h.$('telHw');
    const det = Array.from(telHw.children).find(c => c.tagName === 'DETAILS');
    check('[UX-006] #telHw renders <details class="tel-more">', !!det);
    const sum = det && det.children[0];
    check('[UX-006] <details> has <summary> child', !!sum && sum.tagName === 'SUMMARY');
    det.open = true;
    sum.focus();
    checkEq('[UX-006] summary initially focused', sum, h.document.activeElement);
    checkEq('[UX-006] #srStatus silent on background initial load', '', h.$('srStatus').textContent);

    temp = 63.4;
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    const detAfterLite = Array.from(telHw.children).find(c => c.tagName === 'DETAILS');
    check('[UX-006] 25s lite-poll preserves exact <details> DOM node identity', detAfterLite === det);
    checkEq('[UX-006] 25s lite-poll preserves <details open>', true, det.open);
    check('[UX-006] 25s lite-poll preserves exact <summary> focus (never drops to BODY)', h.document.activeElement === sum);
    check('[UX-006] in-place reconciliation updates SoC temperature text', telHw.textContent.includes('SoC 63.4°C'), telHw.textContent);
    checkEq('[UX-006] 25s lite-poll emits 0 unsolicited #srStatus announcements', '', h.$('srStatus').textContent);

    // Full refresh inserting a new direct pill (balEligible=false) BEFORE <details> preserves focus too!
    balOk = false; temp = 66.8; cpuFreq = 2000;
    h.$('refreshBtn').onclick();
    await h.flushMicrotasks();
    check('[UX-006] full refresh inserting new pill preserves <details> identity & open state',
      Array.from(telHw.children).find(c => c.tagName === 'DETAILS') === det && det.open === true);
    check('[UX-006] full refresh inserting new pill preserves <summary> focus', h.document.activeElement === sum);
    check('[UX-006] explicit #refreshBtn announces via #srStatus',
      h.$('srStatus').textContent.includes('Статус ТВ обновлён'), h.$('srStatus').textContent);
    check('[UX-006] #srStatus stays mounted (never hidden)', !h.$('srStatus').classList.contains('hidden'));
  },

  async 'UX-007'({ html, scriptSrc, check, checkEq }) {
    check('[UX-007] coarse-pointer CSS reveals #kbdBar/#kbdToggle via body.kbd-used',
      /@media \(pointer:coarse\)\{body:not\(\.kbd-used\) \.kbd-bar,body:not\(\.kbd-used\) #kbdToggle\{display:none!important\}\}/.test(html));

    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      return makeJsonResponse(200, { ok: true, result: 'volume_muted' });
    }, { coarsePointer: true });
    await h.flushMicrotasks();
    h.fetchCalls.length = 0;

    checkEq('[UX-007] kbdToggle defaults to ON (aria-pressed=true)', 'true', h.$('kbdToggle').getAttribute('aria-pressed'));
    check('[UX-007] coarse-pointer starts without body.kbd-used', !h.document.body.classList.contains('kbd-used'));

    // First single-char hardware keydown while #kbdToggle is hidden MUST NOT trigger TV action,
    // and MUST reveal #kbdBar/#kbdToggle via body.kbd-used!
    h.document.dispatchEvent({ type: 'keydown', key: 'm', code: 'KeyM', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[UX-007] first single-char key blocked while #kbdToggle hidden on pointer:coarse', 0, h.fetchCalls.length);
    check('[UX-007] hardware keydown reveals #kbdToggle via body.kbd-used', h.document.body.classList.contains('kbd-used'));

    // Once #kbdToggle is visible/reachable, subsequent hardware shortcut works (kbdOn=true)
    h.document.dispatchEvent({ type: 'keydown', key: 'm', code: 'KeyM', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[UX-007] once revealed, KeyM dispatches volume_mute', 1, h.fetchCalls.length);

    // User can now disable single-char shortcuts via #kbdToggle
    h.fetchCalls.length = 0;
    await h.$('kbdToggle').click();
    checkEq('[UX-007] #kbdToggle disables shortcuts', 'false', h.$('kbdToggle').getAttribute('aria-pressed'));
    h.document.dispatchEvent({ type: 'keydown', key: 'm', code: 'KeyM', preventDefault() {} });
    h.document.dispatchEvent({ type: 'keydown', key: 'h', code: 'KeyH', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[UX-007] kbdOn=false blocks single-char shortcuts', 0, h.fetchCalls.length);
  },

  async 'UX-008'({ html, scriptSrc, check, checkEq }) {
    check('[UX-008] CSS removes visual-only .is-unrooted #dpadDetails order:50',
      !/#dpadDetails[^}]*order\s*:\s*50/.test(html));

    let bridgeOn = false;
    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: bridgeOn }));
      if (c.url === '/api/status?scope=lite') return makeJsonResponse(200, { ok: true, bridgeAvailable: bridgeOn });
      return makeJsonResponse(200, { ok: true });
    }, { mobileViewport: true });
    await h.flushMicrotasks();

    const det = h.$('dpadDetails');
    const med = h.$('mediaCard');
    const setCard = h.$('settingsCard');
    const colMain = med.parentNode;
    const colSide = setCard.parentNode;

    check('[UX-008] unrooted mobile (<900px) moves #dpadDetails into .col-side at bottom',
      det.parentNode === colSide && colSide.children[colSide.children.length - 1] === det);

    // Resize to desktop (>=900px) restores #dpadDetails before #mediaCard
    h.mmState.mobileViewport = false;
    h.notifyMediaQueries();
    check('[UX-008] desktop (>=900px) restores #dpadDetails in .col-main before #mediaCard',
      det.parentNode === colMain && det.nextSibling === med);

    // Back to mobile (<900px) unrooted -> bottom again
    h.mmState.mobileViewport = true;
    h.notifyMediaQueries();
    check('[UX-008] mobile resize moves unrooted #dpadDetails back to bottom',
      det.parentNode === colSide && colSide.children[colSide.children.length - 1] === det);

    // Root bridge restored on mobile -> moves back to .col-main before #mediaCard
    bridgeOn = true;
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[UX-008] rooted mobile keeps #dpadDetails in .col-main before #mediaCard',
      det.parentNode === colMain && det.nextSibling === med);

    // Unrooted mobile -> logout restores canonical DOM order
    bridgeOn = false;
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[UX-008] bridge loss on mobile moves #dpadDetails to bottom', det.parentNode === colSide);
    await h.$('logoutBtn').click();
    checkEq('[UX-008] logout restores canonical DOM order before #mediaCard', colMain, det.parentNode);
    checkEq('[UX-008] logout places #dpadDetails immediately before #mediaCard', med, det.nextSibling);
  },

  async 'UX-009'({ html, check }) {
    const rootVars = extractCssVars(html, /:root\{([^}]+)\}/);
    const nightVars = extractCssVars(html, /html\.night-cinema\{([^}]+)\}/);
    const staleMatch = /\.tel-stale #refreshBtn\{[^}]*border-color:([^;}\s]+)/.exec(html);
    check('[UX-009] .tel-stale #refreshBtn sets explicit border-color', !!staleMatch);
    const staleBorderColor = parseColor(staleMatch ? staleMatch[1] : '#000000');

    for (const [themeName, vars] of [['default', rootVars], ['night-cinema', nightVars]]) {
      const bg = parseColor(vars['--bg']);
      const card = parseColor(vars['--card']);
      const btn = parseColor(vars['--btn']);
      const trackUnfilled = parseColor(vars['--track-unfilled']);
      const bdControl = parseColor(vars['--bd-control']);
      const bdAcc = parseColor(vars['--bd-acc']);

      const rTrack = contrastRatio(trackUnfilled, card);
      const rSummaryBg = contrastRatio(compositeOver(bdControl, bg), bg);
      const rSummaryCard = contrastRatio(compositeOver(bdControl, card), card);
      const rNpBtn = contrastRatio(compositeOver(bdAcc, card), card);
      const rStaleBtn = contrastRatio(compositeOver(staleBorderColor, btn), btn);
      const rStaleCard = contrastRatio(compositeOver(staleBorderColor, card), card);

      check(`[UX-009:${themeName}] #volSlider unfilled track contrast >= 3.0 (${rTrack.toFixed(2)}:1)`, rTrack >= 3.0);
      check(`[UX-009:${themeName}] .root-wrap>summary border vs bg >= 3.0 (${rSummaryBg.toFixed(2)}:1)`, rSummaryBg >= 3.0);
      check(`[UX-009:${themeName}] .root-wrap>summary border vs card >= 3.0 (${rSummaryCard.toFixed(2)}:1)`, rSummaryCard >= 3.0);
      check(`[UX-009:${themeName}] .np-btn border contrast >= 3.0 (${rNpBtn.toFixed(2)}:1)`, rNpBtn >= 3.0);
      check(`[UX-009:${themeName}] .tel-stale #refreshBtn border vs btn >= 3.0 (${rStaleBtn.toFixed(2)}:1)`, rStaleBtn >= 3.0);
      check(`[UX-009:${themeName}] .tel-stale #refreshBtn border vs card >= 3.0 (${rStaleCard.toFixed(2)}:1)`, rStaleCard >= 3.0);
    }
  },

  async 'UX-010'({ html, check }) {
    for (const id of ['macIn', 'wolNameIn', 'nightStartIn']) {
      const lblM = new RegExp(`<label[^>]*for="${id}"[^>]*>([^<]+)</label>`, 'i').exec(html);
      const inpM = new RegExp(`<input[^>]*id="${id}"[^>]*>`, 'i').exec(html);
      const ariaM = inpM ? /aria-label="([^"]+)"/i.exec(inpM[0]) : null;
      const visLabel = lblM ? lblM[1].trim() : '';
      const accName = ariaM ? ariaM[1].trim() : visLabel;
      check(`[UX-010] #${id} has visible <label for="${id}">`, visLabel.length > 0);
      check(`[UX-010] #${id} accessible name starts with visible label ("${visLabel}" in "${accName}")`,
        accName.toLowerCase().startsWith(visLabel.toLowerCase()));
    }
  },

  async 'UX-011'({ html, scriptSrc, check, checkEq }) {
    // Reflow & responsive layout rules (UX-011 / UX-020)
    const mq440 = extractBalancedBlock(html, '@media (max-width:440px)');
    const mq360 = extractBalancedBlock(html, '@media (max-width:360px)');
    const mqRmr = extractBalancedBlock(html, '@media (prefers-reduced-motion:reduce)');
    check('[UX-011] .pin-row wraps cleanly', /\.pin-row\{[^}]*flex-wrap:wrap/.test(html));
    check('[UX-011] #pinInput keeps >=10rem min-width for 6 digits', /#pinInput\{[^}]*min-width:10rem/.test(html));
    check('[UX-011] #volSlider reflows onto full-width row below 440px',
      /\.vol-row #volSlider\{[^}]*flex:1 0 100%;width:100%;min-width:7\.5rem/.test(mq440));
    check('[UX-011] h1 & .seg & .np-btn allow flex-wrap with min-width:0',
      /h1\{[^}]*flex-wrap:wrap/.test(html) &&
      /\.seg\{[^}]*flex-wrap:wrap;max-width:100%/.test(html) &&
      /\.np-btn\{[^}]*flex-wrap:wrap/.test(html));
    check('[UX-011] .tag wraps cleanly without overflow', /\.tag\{[^}]*white-space:normal;max-width:100%;overflow-wrap:anywhere/.test(html));
    check('[UX-020] #usbRow buttons allow overflow-wrap:anywhere', /#usbRow button\{[^}]*overflow-wrap:anywhere/.test(html));
    check('[UX-020] .grid2 collapses to 1 column at <=360px', /\.grid2\{grid-template-columns:minmax\(0,1fr\)\}/.test(mq360));
    check('[UX-020] .mob-nav uses left/right/bottom safe-area-inset',
      /\.mob-nav\{[^}]*env\(safe-area-inset-left,0px\)[^}]*env\(safe-area-inset-right,0px\)[^}]*env\(safe-area-inset-bottom,0px\)/.test(html));
    check('[UX-020] .modal-bg uses all 4 safe-area-inset sides',
      /\.modal-bg\{[^}]*env\(safe-area-inset-top,0px\)[^}]*env\(safe-area-inset-right,0px\)[^}]*env\(safe-area-inset-bottom,0px\)[^}]*env\(safe-area-inset-left,0px\)/.test(html));

    // Touch target floor >= 44px (2.75rem) (UX-018)
    check('[UX-018] .chip min-block-size is 2.75rem', /\.chip\{[^}]*min-block-size:2\.75rem/.test(html));
    check('[UX-018] #wpListRefreshBtn min-block-size is 2.75rem', /#wpListRefreshBtn\{[^}]*min-block-size:2\.75rem/.test(html));
    check('[UX-018] .tel-more > summary min-block-size is 2.75rem', /\.tel-more > summary\{[^}]*min-block-size:2\.75rem/.test(html));
    check('[UX-018] .auto-snippets > summary min-block-size is 2.75rem', /\.auto-snippets > summary\{[^}]*min-block-size:2\.75rem/.test(html));
    check('[UX-018] .toast button min-block-size is 2.75rem', /\.toast button\{[^}]*min-block-size:2\.75rem/.test(html));

    // Reduced-motion specificity (UX-021)
    const idxScale = html.indexOf('button:active:not(:disabled){transform:scale(.96)');
    const idxRmr = html.indexOf('@media (prefers-reduced-motion:reduce)');
    check('[UX-021] prefers-reduced-motion block appears after button:active:not(:disabled)', idxScale > 0 && idxRmr > idxScale);
    check('[UX-021] prefers-reduced-motion overrides button:active:not(:disabled) with transform:none',
      /button:active:not\(:disabled\)\{transform:none\}/.test(mqRmr));

    // Runtime UX-019 / QW-UI-01 checks
    let loginMode = '429';
    let actMode = 'ok';
    const h = createHarness(html, scriptSrc, {
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          if (loginMode === '429') return makeJsonResponse(429, { ok: false, error: 'rate_limited' }, { 'Retry-After': '3' });
          return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: loginMode === 'root' }));
        }
        if (actMode === 'net') throw new Error('ECONNRESET');
        if (actMode === '408') return makeJsonResponse(408, { ok: false, error: 'request_timeout' });
        return makeJsonResponse(200, { ok: true, result: 'night_updated' });
      }
    });

    // Landmark check: #mobNav is sibling of <main id="appMain">, NOT nested inside it
    check('[UX-019] #mobNav is top-level sibling of <main id="appMain">',
      h.$('mobNav').parentNode === h.document.body && h.$('mobNav').parentNode === h.$('appMain').parentNode);
    check('[UX-019] #pinInput wired with aria-describedby="pinHint loginErr"',
      h.$('pinInput').getAttribute('aria-describedby') === 'pinHint loginErr');
    check('[UX-019] #pinHint documents 6-digit auto-submit',
      h.$('pinHint').textContent.includes('автоматически'));

    // 429 lockout: announces once via role="alert", then sets aria-live="off" on 1s ticks; disables #pinBtn
    h.$('pinInput').value = '111111';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    checkEq('[UX-019] 429 first tick keeps role="alert"', 'alert', h.$('loginErr').getAttribute('role'));
    check('[UX-019] 429 first tick does not suppress aria-live', h.$('loginErr').getAttribute('aria-live') !== 'off');
    checkEq('[UX-019] 429 sets #pinInput aria-invalid="true"', 'true', h.$('pinInput').getAttribute('aria-invalid'));
    checkEq('[UX-019] 429 disables #pinBtn during lockout', true, h.$('pinBtn').disabled);
    h.timers.fireAll(t => t.ms === 1000);
    checkEq('[UX-019] 429 2nd tick sets aria-live="off" (no 1s alert spam)', 'off', h.$('loginErr').getAttribute('aria-live'));
    h.timers.fireAll(t => t.ms === 1000);
    h.timers.fireAll(t => t.ms === 1000);
    checkEq('[UX-019] lockout expiry re-enables #pinBtn & clears aria-invalid', false, h.$('pinBtn').disabled);
    checkEq('[UX-019] lockout expiry sets aria-invalid="false"', 'false', h.$('pinInput').getAttribute('aria-invalid'));

    // Login unrooted -> #touchpad tabindex='-1'
    loginMode = 'unrooted';
    h.$('pinInput').value = '654321';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-01] disabled #touchpad has tabindex="-1"', '-1', h.$('touchpad').getAttribute('tabindex'));

    // Re-login rooted -> #touchpad tabindex='0'
    loginMode = 'root';
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-01] enabled #touchpad has tabindex="0"', '0', h.$('touchpad').getAttribute('tabindex'));

    // #mobNav moves focus to target section heading
    await h.$('navApps').click();
    check('[QW-UI-01] #mobNav moves focus to target section <h2>',
      h.document.activeElement && h.document.activeElement.tagName === 'H2' && h.document.activeElement.id === 'appsHeading');
    checkEq('[QW-UI-01] focused section heading has tabindex="-1"', '-1', h.document.activeElement.getAttribute('tabindex'));

    // Confirm modal wires aria-describedby="modalDesc" and cleans up on close
    await h.$('rebootBtn').click();
    checkEq('[QW-UI-01] confirm modal sets aria-describedby="modalDesc"', 'modalDesc', h.$('modalBg').getAttribute('aria-describedby'));
    check('[QW-UI-01] modal description has id="modalDesc"', !!h.createdElements.find(e => e.id === 'modalDesc'));
    await h.createdElements.filter(e => e.id === 'rebootCancelBtn').pop().click();
    check('[QW-UI-01] closing modal removes aria-describedby', !h.$('modalBg').getAttribute('aria-describedby'));

    // Action-toast pauses on focusin/pointerenter and resumes on focusout/pointerleave
    await h.$('hdmiSleepBtn').click();
    await h.createdElements.filter(e => e.id === 'confirmOkBtn').pop().click();
    await h.flushMicrotasks();
    check('[QW-UI-01] action toast displayed', h.$('toast').style.display === 'flex' && h.$('toast').classList.contains('has-action'));
    h.$('toast').dispatchEvent({ type: 'pointerenter' });
    h.timers.fireAll();
    check('[QW-UI-01] action toast timer paused on pointerenter (stays visible)', h.$('toast').style.display === 'flex');
    h.$('toast').dispatchEvent({ type: 'pointerleave' });
    h.timers.fireAll();
    check('[QW-UI-01] action toast hides after pointerleave resume', h.$('toast').style.display === 'none');

    // Action network error & 408 immediately sync #offlineBanner + badge; next ok clears offline
    actMode = 'net';
    await h.$('nightBtn').click();
    await h.flushMicrotasks();
    check('[UX-019] foreground action network error shows #offlineBanner immediately', !h.$('offlineBanner').classList.contains('hidden'));
    checkEq('[UX-019] foreground action network error updates #badge', 'Нет связи', h.$('badge').textContent);
    actMode = 'ok';
    await h.$('nightBtn').click();
    await h.flushMicrotasks();
    check('[UX-019] subsequent ok action clears #offlineBanner', h.$('offlineBanner').classList.contains('hidden'));
    actMode = '408';
    await h.$('nightBtn').click();
    await h.flushMicrotasks();
    check('[UX-019] foreground action 408 timeout shows #offlineBanner immediately', !h.$('offlineBanner').classList.contains('hidden'));
    actMode = 'ok';
    await h.$('nightBtn').click();
    await h.flushMicrotasks();

    // Hold-repeat click suppression does NOT swallow keyboard Enter (detail === 0)
    const upBtn = h.allElements.find(e => e.dataset.key === '19');
    h.fetchCalls.length = 0;
    upBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
    h.timers.fireAll(t => t.ms === 420);
    await h.flushMicrotasks();
    upBtn.dispatchEvent({ type: 'pointerup', button: 0 });
    const afterHold = h.fetchCalls.length;
    check('[UX-019] hold repeat dispatched at least 1 key', afterHold >= 1);
    let kbStopped = false;
    upBtn.dispatchEvent({ type: 'click', detail: 0, preventDefault() { kbStopped = true; }, stopImmediatePropagation() { kbStopped = true; } });
    checkEq('[UX-019] keyboard click (detail===0) NOT suppressed after hold-repeat', false, kbStopped);
  },

  async 'QW-UI-02'({ html, scriptSrc, check, checkEq }) {
    const clock = { now: 1700000000000 };
    const FakeDate = makeFakeDateClass(clock);
    const sharedStorage = { ambient_home_pin_v3: '654321' };
    let bridgeOn = true;
    const h = createHarness(html, scriptSrc, {
      initialStorage: sharedStorage,
      Date: FakeDate,
      fetchHandler: async c => {
        if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: bridgeOn }));
        return makeJsonResponse(200, { ok: true });
      }
    });
    await h.flushMicrotasks();

    // 1. Continuous multi-step couch drag on #touchpad (48px threshold, 130ms cadence, no duplicate pointerup)
    await h.$('modePad').click();
    const pad = h.$('touchpad');
    h.fetchCalls.length = 0;
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 1 });
    pad.dispatchEvent({ type: 'pointermove', clientX: 110, clientY: 50, pointerId: 1 }); // +60px -> step 1 (Right 22)
    clock.now += 50;
    pad.dispatchEvent({ type: 'pointermove', clientX: 170, clientY: 50, pointerId: 1 }); // +60px but <130ms -> throttled
    clock.now += 100; // total 150ms >= 130ms
    pad.dispatchEvent({ type: 'pointermove', clientX: 175, clientY: 50, pointerId: 1 }); // step 2 (Right 22)
    clock.now += 150;
    pad.dispatchEvent({ type: 'pointermove', clientX: 175, clientY: 110, pointerId: 1 }); // step 3 (Down 20)
    pad.dispatchEvent({ type: 'pointerup', clientX: 175, clientY: 110, button: 0, pointerId: 1 }); // must NOT emit extra flick
    await h.flushMicrotasks();
    const dragCodes = h.fetchCalls.filter(c => c.url === '/api/key').map(c => JSON.parse(c.body).code);
    checkEq('[QW-UI-02] continuous drag emits [22,22,20] with 130ms cadence & 0 duplicate pointerup',
      JSON.stringify([22, 22, 20]), JSON.stringify(dragCodes));

    // Single-flick (<48px, >=24px) still works cleanly
    h.fetchCalls.length = 0;
    pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 2 });
    pad.dispatchEvent({ type: 'pointermove', clientX: 82, clientY: 50, pointerId: 2 }); // +32px (<48)
    pad.dispatchEvent({ type: 'pointerup', clientX: 82, clientY: 50, button: 0, pointerId: 2 });
    await h.flushMicrotasks();
    checkEq('[QW-UI-02] single-flick (32px) emits 1 Right key (22)',
      JSON.stringify([22]), JSON.stringify(h.fetchCalls.filter(c => c.url === '/api/key').map(c => JSON.parse(c.body).code)));

    // 2. Back-hold (550ms on data-key=4 -> Home code 3 & suppresses trailing click)
    const backBtn = h.allElements.find(e => e.dataset.key === '4');
    h.fetchCalls.length = 0;
    backBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
    h.timers.fireAll(t => t.ms === 550);
    await h.flushMicrotasks();
    backBtn.dispatchEvent({ type: 'pointerup', button: 0 });
    let backClickSuppressed = false;
    backBtn.dispatchEvent({ type: 'click', detail: 1, preventDefault() { backClickSuppressed = true; }, stopImmediatePropagation() { backClickSuppressed = true; } });
    await h.flushMicrotasks();
    checkEq('[QW-UI-02] Back 550ms hold dispatches Home (code 3) and not Back (4)',
      JSON.stringify([3]), JSON.stringify(h.fetchCalls.filter(c => c.url === '/api/key').map(c => JSON.parse(c.body).code)));
    checkEq('[QW-UI-02] Back 550ms hold suppresses trailing mouse click', true, backClickSuppressed);

    // Short tap (<550ms) still dispatches Back (code 4)
    h.fetchCalls.length = 0;
    backBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
    backBtn.dispatchEvent({ type: 'pointerup', button: 0 });
    await backBtn.click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-02] short Back tap dispatches Back (code 4)',
      JSON.stringify([4]), JSON.stringify(h.fetchCalls.filter(c => c.url === '/api/key').map(c => JSON.parse(c.body).code)));

    // Blur cancels Back-hold cleanly before 550ms
    h.fetchCalls.length = 0;
    backBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
    h.window.dispatchEvent({ type: 'blur' });
    h.timers.fireAll(t => t.ms === 550);
    await h.flushMicrotasks();
    checkEq('[QW-UI-02] blur cancels pending Back-hold timer', 0, h.fetchCalls.length);

    // 3. Russian-layout physical e.code hotkeys
    h.document.activeElement = h.document.body;
    const keyCases = [
      [{ key: 'с', code: 'KeyC' }, '/api/key', '{"code":82}'],
      [{ key: 'т', code: 'KeyN' }, '/api/action', '{"action":"night_toggle"}'],
      [{ key: 'х', code: 'BracketLeft' }, '/api/action', '{"action":"media_prev"}'],
      [{ key: 'ъ', code: 'BracketRight' }, '/api/action', '{"action":"media_next"}']
    ];
    for (const [ev, url, body] of keyCases) {
      h.fetchCalls.length = 0;
      h.document.dispatchEvent(Object.assign({ type: 'keydown', preventDefault() {} }, ev));
      await h.flushMicrotasks();
      checkEq(`[QW-UI-02] Russian ${ev.code} (${ev.key}) -> ${url} ${body}`,
        `${url} ${body}`, h.fetchCalls[0] ? `${h.fetchCalls[0].url} ${h.fetchCalls[0].body}` : 'NONE');
    }
    h.document.dispatchEvent({ type: 'keydown', key: '.', code: 'Slash', preventDefault() {} });
    checkEq('[QW-UI-02] Slash focuses #appSearch', h.$('appSearch'), h.document.activeElement);
    h.document.activeElement = h.document.body;
    h.document.dispatchEvent({ type: 'keydown', key: 'е', code: 'KeyT', preventDefault() {} });
    checkEq('[QW-UI-02] KeyT (е) focuses #textInput', h.$('textInput'), h.document.activeElement);

    // Ignored inside INPUT
    h.fetchCalls.length = 0;
    h.document.dispatchEvent({ type: 'keydown', key: 'т', code: 'KeyN', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[QW-UI-02] e.code hotkeys ignored when focus is in #textInput', 0, h.fetchCalls.length);

    // 4. #appSearch Enter launches top visible app, Escape clears, & filters #dockEditor disabling up/down
    h.fetchCalls.length = 0;
    h.$('appSearch').value = 'smart';
    h.$('appSearch').dispatchEvent({ type: 'input' });
    h.$('appSearch').dispatchEvent({ type: 'keydown', key: 'Enter', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[QW-UI-02] #appSearch Enter launches top visible app',
      JSON.stringify({ package: 'org.smarttube.stable' }), h.fetchCalls[0] && h.fetchCalls[0].body);

    // Open Dock Editor while filtered -> filters rows & disables up/down arrows
    await h.$('toggleDockEdit').click();
    const filteredRows = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
    checkEq('[QW-UI-02] #dockEditor filters live to 1 matching row', 1, filteredRows.length);
    const moveBtns = filteredRows[0] ? Array.from(filteredRows[0].children).filter(c => c.dataset.dockAction === 'up' || c.dataset.dockAction === 'down') : [];
    check('[QW-UI-02] #dockEditor disables up/down move arrows while search filter is active',
      moveBtns.length === 2 && moveBtns.every(b => b.disabled === true));

    // Escape clears #appSearch and restores all Dock rows
    h.$('appSearch').dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {} });
    checkEq('[QW-UI-02] #appSearch Escape clears value', '', h.$('appSearch').value);
    const allRows = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
    check('[QW-UI-02] #appSearch Escape restores full #dockEditor list', allRows.length >= 2);

    // Unrooted mode: KeyC blocked, while KeyN / BracketLeft / BracketRight / Slash / KeyT still work
    bridgeOn = false;
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    h.document.activeElement = h.document.body;
    h.fetchCalls.length = 0;
    h.document.dispatchEvent({ type: 'keydown', key: 'с', code: 'KeyC', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[QW-UI-02] unrooted KeyC sends 0 requests', 0, h.fetchCalls.length);
    h.document.dispatchEvent({ type: 'keydown', key: 'т', code: 'KeyN', preventDefault() {} });
    await h.flushMicrotasks();
    checkEq('[QW-UI-02] unrooted KeyN still triggers night_toggle', '{"action":"night_toggle"}', h.fetchCalls[0] && h.fetchCalls[0].body);

    // 5. Persistence of nav mode & #kbdToggle across reopen
    await h.$('kbdToggle').click(); // OFF
    checkEq('[QW-UI-02] nav mode persisted to localStorage', 'pad', h.lsBacking.get('ambient_home_nav_mode_v1'));
    checkEq('[QW-UI-02] kbdOn persisted to localStorage', '0', h.lsBacking.get('ambient_home_kbd_on_v1'));

    const persisted = Object.fromEntries(h.lsBacking.entries());
    const h2 = createHarness(html, scriptSrc, {
      initialStorage: persisted,
      fetchHandler: async () => makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }))
    });
    await h2.flushMicrotasks();
    check('[QW-UI-02] reopening PWA restores Touchpad mode', !h2.$('padBox').classList.contains('hidden') && h2.$('modePad').classList.contains('active'));
    checkEq('[QW-UI-02] reopening PWA restores #kbdToggle OFF', 'false', h2.$('kbdToggle').getAttribute('aria-pressed'));
  },

  async 'QW-UI-04'({ html, scriptSrc, check, checkEq }) {
    // 1. Volume .is-pending + CONCURRENCY-008 fence + withBusy contextual labels + shotDlBtn flash + target toasts + #urlPkgSel
    let volDef = null;
    let shotDef = null;
    let exportDef = null;
    let cityDef = null;
    let pinDef = null;
    const h = createHarness(html, scriptSrc, {
      fetchHandler: async c => {
        if (c.url === '/api/status') {
          if (pinDef) { const d = pinDef; pinDef = null; return await d.promise; }
          return makeJsonResponse(200, sampleValidStatus({
            bridgeAvailable: true,
            usb: [{ id: 'usb-1', label: 'Kingston 64GB' }]
          }));
        }
        if (c.url === '/api/action') {
          const b = JSON.parse(c.body);
          if (b.action === 'volume_set' && volDef) return await volDef.promise;
          return makeJsonResponse(200, { ok: true, result: 'ok' });
        }
        if (c.url === '/api/screenshot' && shotDef) return await shotDef.promise;
        if (c.url === '/api/backup' && exportDef) return await exportDef.promise;
        if (c.url === '/api/config' && cityDef) return await cityDef.promise;
        return makeJsonResponse(200, { ok: true });
      }
    });

    // Contextual busy label + aria-busy on #pinBtn
    const dPin = deferred();
    pinDef = dPin;
    h.$('pinInput').value = '654321';
    const pinClick = h.$('pinBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-04] #pinBtn sets aria-busy="true" while logging in', 'true', h.$('pinBtn').getAttribute('aria-busy'));
    checkEq('[QW-UI-04] #pinBtn shows contextual "Вход…" label', 'Вход…', h.$('pinBtn').textContent);
    check('[QW-UI-04] #pinBtn adds .is-busy class', h.$('pinBtn').classList.contains('is-busy'));
    dPin.resolve(makeJsonResponse(200, sampleValidStatus({
      bridgeAvailable: true,
      usb: [{ id: 'usb-1', label: 'Kingston 64GB' }]
    })));
    await pinClick;
    await h.flushMicrotasks();
    checkEq('[QW-UI-04] #pinBtn restores "Войти" & aria-busy="false"', 'Войти', h.$('pinBtn').textContent);
    checkEq('[QW-UI-04] #pinBtn aria-busy restored', 'false', h.$('pinBtn').getAttribute('aria-busy'));

    // #volVal .is-pending while debouncing & in-flight
    volDef = deferred();
    h.$('volSlider').value = '11';
    h.$('volSlider').dispatchEvent({ type: 'input' });
    check('[QW-UI-04] #volVal gets .is-pending during slider debounce', h.$('volVal').classList.contains('is-pending'));
    h.timers.fireAll(t => t.ms === 180);
    await h.flushMicrotasks();
    check('[QW-UI-04] #volVal retains .is-pending while volume_set is in-flight', h.$('volVal').classList.contains('is-pending'));
    volDef.resolve(makeJsonResponse(200, { ok: true, state: { volume: { level: 11, max: 15, muted: false } } }));
    await h.flushMicrotasks();
    check('[QW-UI-04] #volVal clears .is-pending once volume_set completes', !h.$('volVal').classList.contains('is-pending'));

    // Contextual busy labels on #shotBtn, #exportBtn, #saveCityBtn + #shotDlBtn 1.5s flash
    shotDef = deferred();
    const shotP = h.$('shotBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-04] #shotBtn shows "Снимок…" & aria-busy="true"', 'Снимок…|true',
      `${h.$('shotBtn').textContent}|${h.$('shotBtn').getAttribute('aria-busy')}`);
    shotDef.resolve({ ok: true, status: 200, headers: { get() { return null; } }, async blob() { return new Blob([new Uint8Array([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0])], { type: 'image/png' }); } });
    await shotP;
    await h.flushMicrotasks();
    check('[QW-UI-04] #shotBtn restores label & SVG children after screenshot',
      h.$('shotBtn').textContent.includes('Скриншот ТВ') && h.$('shotBtn').getAttribute('aria-busy') === 'false');
    const dlBtn = h.createdElements.filter(e => e.id === 'shotDlBtn').pop();
    await dlBtn.click();
    checkEq('[QW-UI-04] #shotDlBtn flashes "✓ Скачано"', '✓ Скачано', dlBtn.textContent);
    h.timers.fireAll(t => t.ms === 1500);
    check('[QW-UI-04] #shotDlBtn restores "Скачать PNG" after 1.5s', dlBtn.textContent.includes('Скачать PNG'));
    await h.createdElements.filter(e => e.id === 'modalCloseBtn').pop().click();

    exportDef = deferred();
    const expP = h.$('exportBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-04] #exportBtn shows "Экспорт…"', 'Экспорт…', h.$('exportBtn').textContent);
    exportDef.resolve({ ok: true, status: 200, headers: { get() { return null; } }, async text() { return '{"schemaVersion":3}'; } });
    await expP;
    await h.flushMicrotasks();
    check('[QW-UI-04] #exportBtn restores original label', h.$('exportBtn').textContent.includes('Скачать бэкап'));

    cityDef = deferred();
    h.$('cityIn').value = 'Казань';
    const cityP = h.$('saveCityBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-04] #saveCityBtn shows "Поиск…"', 'Поиск…', h.$('saveCityBtn').textContent);
    cityDef.resolve(makeJsonResponse(200, { ok: true }));
    await cityP;
    await h.flushMicrotasks();
    checkEq('[QW-UI-04] #saveCityBtn restores "Сохранить"', 'Сохранить', h.$('saveCityBtn').textContent);

    // Forcestop & USB toasts include target names
    const killBtn = Array.from(h.$('appsBox').children[0].children).find(c => c.classList.contains('kill'));
    await killBtn.click();
    await h.createdElements.filter(e => e.id === 'confirmOkBtn').pop().click();
    await h.flushMicrotasks();
    check('[QW-UI-04] forcestop toast includes target app name', h.$('toast').textContent.includes('Остановлено: SmartTube'), h.$('toast').textContent);

    const usbBtn = h.$('usbRow').children[0];
    await usbBtn.click();
    await h.createdElements.filter(e => e.id === 'confirmOkBtn').pop().click();
    await h.flushMicrotasks();
    check('[QW-UI-04] USB eject toast includes drive label', h.$('toast').textContent.includes('USB извлечён: Kingston 64GB'), h.$('toast').textContent);

    // #urlPkgSel: lazily materialized on focus from non-virtual lastApps, sends {url} when default, {url, package} when selected
    h.$('urlPkgSel').dispatchEvent({ type: 'focus', target: h.$('urlPkgSel') });
    const pkgOpts = Array.from(h.$('urlPkgSel').children).map(o => o.value);
    check('[QW-UI-04] #urlPkgSel has default "" + non-virtual apps (excludes virtual shortcut)',
      pkgOpts[0] === '' && pkgOpts.includes('org.smarttube.stable') && !pkgOpts.includes('com.will.ambienthome.shortcut.wol'));
    h.fetchCalls.length = 0;
    h.$('urlIn').value = 'https://example.com/v1';
    h.$('urlPkgSel').value = '';
    await h.$('openUrlBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-04] #urlPkgSel default sends exact {url} without package key',
      JSON.stringify({ url: 'https://example.com/v1' }), h.fetchCalls[0] && h.fetchCalls[0].body);

    h.fetchCalls.length = 0;
    h.$('urlIn').value = 'https://example.com/v2';
    h.$('urlPkgSel').value = 'org.smarttube.stable';
    h.$('urlPkgSel').dispatchEvent({ type: 'change' });
    checkEq('[QW-UI-04] #urlPkgSel persists selection in localStorage', 'org.smarttube.stable', h.lsBacking.get('ambient_home_url_pkg_v1'));
    await h.$('openUrlBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-04] #urlPkgSel selected sends {url, package}',
      JSON.stringify({ url: 'https://example.com/v2', package: 'org.smarttube.stable' }), h.fetchCalls[0] && h.fetchCalls[0].body);

    // 2. Same-origin XMLHttpRequest wallpaper upload: progress, cancel, transient retry, permanent clear, logout abort
    const xhrInstances = [];
    class FakeXHR {
      constructor() {
        this.upload = { onprogress: null };
        this.headers = {};
        this.status = 0;
        this.responseText = '';
        this.aborted = false;
        xhrInstances.push(this);
      }
      open(m, u) { this.method = m; this.url = u; }
      setRequestHeader(k, v) { this.headers[k] = v; }
      getResponseHeader(k) { return this._resHeaders && this._resHeaders[String(k).toLowerCase()] || null; }
      send(body) { this.sentBody = body; }
      abort() { this.aborted = true; if (typeof this.onabort === 'function') this.onabort(); }
      emitProgress(loaded, total) {
        if (this.upload && typeof this.upload.onprogress === 'function') {
          this.upload.onprogress({ lengthComputable: true, loaded, total });
        }
      }
      emitLoad(status, obj, resHeaders = {}) {
        this.status = status;
        this.responseText = JSON.stringify(obj);
        this._resHeaders = resHeaders;
        if (typeof this.onload === 'function') this.onload();
      }
    }

    const hx = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      return makeJsonResponse(200, { ok: true, wallpapers: [] });
    }, { XMLHttpRequest: FakeXHR });
    await hx.flushMicrotasks();

    // Progress + user cancel -> preserves wpFile & preview
    const fakeImg = makeFakeJpegFile(1024 * 1024);
    hx.$('wpFile').files = [fakeImg];
    hx.$('wpFile').value = 'C:\\fakepath\\wall.jpg';
    hx.$('wpFile').dispatchEvent({ type: 'change' });
    await hx.flushMicrotasks();
    check('[QW-UI-04] wpPreview shown after selecting valid JPEG', !hx.$('wpPreview').classList.contains('hidden'));

    const upCancelP = hx.$('wpUploadBtn').click();
    await hx.flushMicrotasks();
    const x1 = xhrInstances[xhrInstances.length - 1];
    checkEq('[QW-UI-04] XHR sends POST /api/wallpaper', 'POST /api/wallpaper', `${x1.method} ${x1.url}`);
    checkEq('[QW-UI-04] XHR sets X-Auth-Token header', '654321', x1.headers['X-Auth-Token']);
    check('[QW-UI-04] #wpProgressWrap visible during upload', !hx.$('wpProgressWrap').classList.contains('hidden'));
    x1.emitProgress(512 * 1024, 1024 * 1024);
    checkEq('[QW-UI-04] #wpProgress updates to 50%', '50', hx.$('wpProgress').value);
    check('[QW-UI-04] #wpProgressTxt displays MB and %', hx.$('wpProgressTxt').textContent.includes('0.50 / 1.00 МБ · 50%'), hx.$('wpProgressTxt').textContent);

    await hx.$('wpCancelBtn').click();
    await upCancelP;
    await hx.flushMicrotasks();
    checkEq('[QW-UI-04] #wpCancelBtn aborts XHR', true, x1.aborted);
    check('[QW-UI-04] cancel shows warn toast', hx.$('toast').classList.contains('is-warn') && hx.$('toast').textContent.includes('отменена'));
    check('[QW-UI-04] cancel preserves wpFile & #wpPreview for retry',
      hx.$('wpFile').value === 'C:\\fakepath\\wall.jpg' && !hx.$('wpPreview').classList.contains('hidden'));
    check('[QW-UI-04] #wpProgressWrap hides after cancel', hx.$('wpProgressWrap').classList.contains('hidden'));

    // Transient 503, 408 timeout & 0 network error all preserve wpFile & #wpPreview for 1-tap retry
    const up503P = hx.$('wpUploadBtn').click();
    await hx.flushMicrotasks();
    xhrInstances[xhrInstances.length - 1].emitLoad(503, { ok: false, error: 'service_unavailable' }, { 'retry-after': '2' });
    await up503P;
    await hx.flushMicrotasks();
    check('[QW-UI-04] transient 503 preserves wpFile & #wpPreview',
      hx.$('wpFile').value === 'C:\\fakepath\\wall.jpg' && !hx.$('wpPreview').classList.contains('hidden'));

    const up408P = hx.$('wpUploadBtn').click();
    await hx.flushMicrotasks();
    xhrInstances[xhrInstances.length - 1].ontimeout();
    await up408P;
    await hx.flushMicrotasks();
    check('[QW-UI-04] transient 408 preserves wpFile & #wpPreview & syncs offline',
      hx.$('wpFile').value === 'C:\\fakepath\\wall.jpg' && !hx.$('wpPreview').classList.contains('hidden') && !hx.$('offlineBanner').classList.contains('hidden'));

    const up0P = hx.$('wpUploadBtn').click();
    await hx.flushMicrotasks();
    xhrInstances[xhrInstances.length - 1].onerror();
    await up0P;
    await hx.flushMicrotasks();
    check('[QW-UI-04] transient network error (0) preserves wpFile & #wpPreview',
      hx.$('wpFile').value === 'C:\\fakepath\\wall.jpg' && !hx.$('wpPreview').classList.contains('hidden'));

    // 200 OK clears wpFile & #wpPreview and clears offline banner
    const up200P = hx.$('wpUploadBtn').click();
    await hx.flushMicrotasks();
    xhrInstances[xhrInstances.length - 1].emitLoad(200, { ok: true, message: 'saved' });
    await up200P;
    await hx.flushMicrotasks();
    check('[QW-UI-04] 200 OK clears wpFile, hides #wpPreview & clears offline state',
      hx.$('wpFile').value === '' && hx.$('wpPreview').classList.contains('hidden') && hx.$('offlineBanner').classList.contains('hidden'));

    // Permanent 413 clears wpFile & #wpPreview
    hx.$('wpFile').files = [fakeImg];
    hx.$('wpFile').value = 'C:\\fakepath\\wall413.jpg';
    hx.$('wpFile').dispatchEvent({ type: 'change' });
    await hx.flushMicrotasks();
    const up413P = hx.$('wpUploadBtn').click();
    await hx.flushMicrotasks();
    xhrInstances[xhrInstances.length - 1].emitLoad(413, { ok: false, error: 'payload_too_large' });
    await up413P;
    await hx.flushMicrotasks();
    check('[QW-UI-04] permanent 413 clears wpFile & hides #wpPreview',
      hx.$('wpFile').value === '' && hx.$('wpPreview').classList.contains('hidden'));

    // Fetch fallback when XMLHttpRequest is absent also supports #wpCancelBtn cleanly
    let fetchAborted = false;
    const hf = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      if (c.url === '/api/wallpaper') {
        return await new Promise((_, rej) => {
          c.signal.addEventListener('abort', () => {
            fetchAborted = true;
            const err = new Error('aborted'); err.name = 'AbortError'; rej(err);
          });
        });
      }
      return makeJsonResponse(200, { ok: true });
    });
    await hf.flushMicrotasks();
    hf.$('wpFile').files = [fakeImg];
    hf.$('wpFile').value = 'C:\\fakepath\\fallback.jpg';
    const upFbP = hf.$('wpUploadBtn').click();
    await hf.flushMicrotasks();
    await hf.$('wpCancelBtn').click();
    await upFbP;
    await hf.flushMicrotasks();
    check('[QW-UI-04] fetch fallback supports #wpCancelBtn abort & preserves wpFile',
      fetchAborted && hf.$('wpFile').value === 'C:\\fakepath\\fallback.jpg' && hf.$('toast').textContent.includes('отменена'));

    // Logout mid-XHR aborts silently (CONCURRENCY-009)
    hx.$('wpFile').files = [fakeImg];
    hx.$('wpFile').value = 'C:\\fakepath\\wall2.jpg';
    const upLogP = hx.$('wpUploadBtn').click();
    await hx.flushMicrotasks();
    const xLog = xhrInstances[xhrInstances.length - 1];
    await hx.$('logoutBtn').click();
    await upLogP;
    await hx.flushMicrotasks();
    checkEq('[QW-UI-04] logout aborts in-flight XHR upload', true, xLog.aborted);
    checkEq('[QW-UI-04] logout mid-XHR leaves 0 leaked toast', 'none', hx.$('toast').style.display);
  },

  async 'QW-UI-05'({ html, scriptSrc, check, checkEq }) {
    check('[QW-UI-05] Obsidian Glass top-lit card gradient present', /linear-gradient\(180deg,var\(--card-top\),var\(--card\)\)/.test(html));
    check('[QW-UI-05] Obsidian Glass top inner specular glint present', /inset 0 1px 0 var\(--glint\)/.test(html));
    const supBf = extractBalancedBlock(html, '@supports (backdrop-filter:blur(12px))');
    check('[QW-UI-05] @supports (backdrop-filter:blur(12px)) present for .mob-nav/.toast',
      supBf.includes('.mob-nav') && supBf.includes('.toast') && supBf.includes('backdrop-filter:blur('));
    check('[QW-UI-05] html.night-cinema warm dark-room tokens defined', /html\.night-cinema\{--bg:#0b0807/.test(html));
    check('[QW-UI-05] @media (forced-colors:active) preserved', /@media \(forced-colors:active\)/.test(html));

    const noScript = html.replace(/<script[\s\S]*?<\/script>/gi, '');
    const staticSvgs = noScript.match(/<svg\b[^>]*>/gi) || [];
    check('[QW-UI-05] static buttons use monochrome inline <svg class="ico" stroke="currentColor">',
      staticSvgs.length >= 20 && staticSvgs.every(s => /aria-hidden="true"/.test(s) && /class="ico"/.test(s) && /stroke="currentColor"/.test(s)));

    let nightActive = true;
    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        return makeJsonResponse(200, sampleValidStatus({
          bridgeAvailable: true,
          nightActive,
          usb: [{ id: 'u1', label: 'USB-1' }],
          uploadedWallpapers: ['wall1.jpg']
        }));
      }
      if (c.url === '/api/status?scope=lite') {
        return makeJsonResponse(200, { ok: true, nightActive });
      }
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();

    check('[QW-UI-05] nightActive=true sets html.night-cinema', h.document.documentElement.classList.contains('night-cinema'));
    checkEq('[QW-UI-05] nightActive=true updates theme-color to #0b0807', '#0b0807', h.$('themeColorMeta').getAttribute('content'));

    // Open Dock Editor too so ALL 6 dynamic containers are populated
    await h.$('toggleDockEdit').click();
    for (const cid of ['appsBox', 'usbRow', 'afrRow', 'telHw', 'dockEditor', 'wpListBox']) {
      const svgs = collectDescendants(h.$(cid)).filter(el => el.tagName === 'SVG');
      checkEq(`[QW-UI-05] dynamic container #${cid} has strictly 0 <svg> elements`, 0, svgs.length);
    }

    // nightActive=false removes html.night-cinema & restores #090d14
    nightActive = false;
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[QW-UI-05] nightActive=false removes html.night-cinema', !h.document.documentElement.classList.contains('night-cinema'));
    checkEq('[QW-UI-05] nightActive=false restores theme-color #090d14', '#090d14', h.$('themeColorMeta').getAttribute('content'));

    // Logout resets night-cinema
    nightActive = true;
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    await h.$('logoutBtn').click();
    check('[QW-UI-05] logout clears html.night-cinema & restores #090d14',
      !h.document.documentElement.classList.contains('night-cinema') && h.$('themeColorMeta').getAttribute('content') === '#090d14');
  },

  async 'QW-UI-06'({ html, scriptSrc, check, checkEq }) {
    // Unify 'Web-пульт' naming & A2HS standalone CSS
    check('[QW-UI-06] title & header use unified "Web-пульт"',
      /<title>[^<]*Web-пульт[^<]*<\/title>/.test(html) && /<header[\s\S]*?Web-пульт[\s\S]*?<\/header>/.test(html));
    check('[QW-UI-06] zero legacy "веб-пульт" spelling remains', !/веб-пульт/i.test(html));
    check('[QW-UI-06] CSS hides #a2hsHint in display-mode:standalone',
      /@media \(display-mode:standalone\)\{#a2hsHint\{display:none!important\}\}/.test(html));

    // Probe errMsg directly for path-branched storage_write_failed & new ERR_MAP entries
    const probeSrc = scriptSrc.replace(/\}\)\(\);\s*$/, '\n  window.__errMsg = errMsg;\n})();');
    let backupResp = { ok: true, changed: true, warnings: ['weather.city skipped', '<img src=x onerror=alert(1)>'] };
    let rollbackResp = { status: 409, body: { ok: false, error: 'undo_unavailable' } };
    const h = mkAuth(html, probeSrc, async c => {
      if (c.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
      if (c.url === '/api/backup' && c.method === 'POST') return makeJsonResponse(200, backupResp);
      if (c.url === '/api/backup/rollback') return makeJsonResponse(rollbackResp.status, rollbackResp.body);
      return makeJsonResponse(200, { ok: true });
    });
    await h.flushMicrotasks();

    const em = h.window.__errMsg;
    const backupSwf = em({ status: 500, path: '/api/backup', data: { error: 'storage_write_failed' } }, '');
    const wpSwf = em({ status: 500, path: '/api/wallpaper', data: { error: 'storage_write_failed' } }, '');
    check('[QW-UI-06] storage_write_failed on /api/backup reports backup undo error (not wallpaper)',
      backupSwf.includes('бэкап') && !backupSwf.includes('обои'), backupSwf);
    check('[QW-UI-06] storage_write_failed on /api/wallpaper still reports wallpaper error',
      wpSwf.includes('обои'), wpSwf);
    check('[QW-UI-06] ERR_MAP resolves settings_open_failed',
      em({ status: 500, data: { error: 'settings_open_failed' } }, 'FB').includes('настройки'));
    check('[QW-UI-06] ERR_MAP resolves invalid_broadcast_ip',
      em({ status: 400, data: { error: 'invalid_broadcast_ip' } }, 'FB').includes('IP'));
    check('[QW-UI-06] ERR_MAP resolves invalid_chunk',
      em({ status: 400, data: { error: 'invalid_chunk' } }, 'FB').includes('chunked'));
    const br11 = em({ status: 500, data: { error: 'bridge_errno_11' } }, 'FB');
    check('[QW-UI-06] bridge_errno_11 keeps "Ошибка root-моста (11)" prefix & adds hint',
      br11.startsWith('Ошибка root-моста (11)') && br11.includes('занят'), br11);

    // 1-char city local validation (0 fetches) vs empty city (allowed)
    h.fetchCalls.length = 0;
    h.$('cityIn').value = 'М';
    await h.$('saveCityBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-06] 1-char city rejected locally with 0 fetches', 0, h.fetchCalls.length);
    check('[QW-UI-06] 1-char city shows minimum-2-chars error toast', h.$('toast').textContent.includes('2 символа'), h.$('toast').textContent);

    h.$('cityIn').value = '';
    await h.$('saveCityBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-UI-06] empty city still allowed to disable weather', '/api/config', h.fetchCalls[0] && h.fetchCalls[0].url);

    // PROTO-006: POST /api/backup 200 OK with warnings[] -> warn toast + literal text (XSS-safe) + Undo button
    h.$('backupFile').files = [makeFakeBackupFile({ schemaVersion: 3, weather: { city: 'Москва' } })];
    h.$('backupFile').dispatchEvent({ type: 'change' });
    await h.flushMicrotasks();
    await h.createdElements.filter(e => e.id === 'backupConfirmBtn').pop().click();
    await h.flushMicrotasks();
    check('[PROTO-006] backup warnings[] renders warn toast with has-action',
      h.$('toast').classList.contains('is-warn') && h.$('toast').classList.contains('has-action'));
    check('[PROTO-006] backup warnings[] summarizes skipped fields safely via textContent',
      h.$('toast').textContent.includes('weather.city skipped') && h.$('toast').textContent.includes('<img src=x onerror=alert(1)>'));
    checkEq('[PROTO-006] backup warnings[] injects 0 <img> elements into #toast',
      0, collectDescendants(h.$('toast')).filter(e => e.tagName === 'IMG').length);
    check('[PROTO-006] backup warnings[] keeps Undo button & reveals #backupUndoRow',
      !h.$('backupUndoRow').classList.contains('hidden') &&
      Array.from(h.$('toast').children).some(c => c.tagName === 'BUTTON' && c.textContent === 'Откатить'));

    // Rollback 409 undo_unavailable hides #backupUndoRow
    await h.$('rollbackBackupBtn').click();
    await h.createdElements.filter(e => e.id === 'rollbackConfirmBtn').pop().click();
    await h.flushMicrotasks();
    check('[QW-UI-06] rollback 409 undo_unavailable hides #backupUndoRow', h.$('backupUndoRow').classList.contains('hidden'));

    // A2HS dismissible hint + standalone auto-hide
    check('[QW-UI-06] #a2hsHint visible in browser mode before dismiss', !h.$('a2hsHint').classList.contains('hidden'));
    await h.$('a2hsDismissBtn').click();
    check('[QW-UI-06] #a2hsDismissBtn hides #a2hsHint & persists flag',
      h.$('a2hsHint').classList.contains('hidden') && h.lsBacking.get('ambient_home_a2hs_dismissed_v1') === '1');
    const hStd = mkAuth(html, scriptSrc, async () => makeJsonResponse(200, sampleValidStatus()), { standalone: true });
    await hStd.flushMicrotasks();
    check('[QW-UI-06] #a2hsHint hidden automatically in display-mode:standalone', hStd.$('a2hsHint').classList.contains('hidden'));
  },

  async 'PROTO-006'(ctx) {
    // Alias for --only=PROTO-006 running focused backup warnings[] verification
    await WAVE42C2_CASES['QW-UI-06'](ctx);
  },

  async 'QW-FT-02'({ html, scriptSrc, check, checkEq }) {
    let mediaDef = null;
    let liteDef = null;
    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        return makeJsonResponse(200, sampleValidStatus({
          bridgeAvailable: true,
          nowPlaying: { active: true, playing: true, title: 'Bohemian Rhapsody', artist: 'Queen', appLabel: 'YouTube Music', packageName: 'com.google.android.apps.youtube.music' }
        }));
      }
      if (c.url === '/api/status?scope=lite' && liteDef) return await liteDef.promise;
      if (c.url === '/api/action' && mediaDef) return await mediaDef.promise;
      return makeJsonResponse(200, { ok: true, result: 'launched' });
    });
    await h.flushMicrotasks();

    checkEq('[QW-FT-02] #npArtist renders artist + appLabel', 'Queen · YouTube Music', h.$('npArtist').textContent);
    check('[QW-FT-02] #npToggleBtn has NO data-act attribute (preserves 16 button[data-act])',
      !h.$('npToggleBtn').dataset.act);
    checkEq('[QW-FT-02] #npToggleBtn shows Pause label when playing', 'Пауза', h.$('npToggleBtn').getAttribute('aria-label'));

    // #nowPlayingBtn click-to-launch stays intact
    h.fetchCalls.length = 0;
    await h.$('nowPlayingBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-FT-02] #nowPlayingBtn still launches player package',
      JSON.stringify({ package: 'com.google.android.apps.youtube.music' }), h.fetchCalls[0] && h.fetchCalls[0].body);

    // #npToggleBtn dispatches media_pause & fences overlapping stale lite-poll (CONCURRENCY-008)
    liteDef = deferred();
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();

    mediaDef = deferred();
    h.fetchCalls.length = 0;
    const pauseP = h.$('npToggleBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-FT-02] #npToggleBtn dispatches media_pause when playing===true',
      JSON.stringify({ action: 'media_pause' }), h.fetchCalls[0] && h.fetchCalls[0].body);

    // Stale lite-poll (playing: true) resolves WHILE media_pause is in-flight -> MUST NOT clobber
    liteDef.resolve(makeJsonResponse(200, {
      ok: true,
      nowPlaying: { active: true, playing: true, title: 'Bohemian Rhapsody', artist: 'Queen', appLabel: 'YouTube Music' }
    }));
    await h.flushMicrotasks();

    mediaDef.resolve(makeJsonResponse(200, {
      ok: true,
      result: 'media_pause',
      state: { nowPlaying: { active: true, playing: false, title: 'Bohemian Rhapsody', artist: '', appLabel: 'YouTube Music', packageName: 'com.google.android.apps.youtube.music' } }
    }));
    await pauseP;
    await h.flushMicrotasks();
    checkEq('[QW-FT-02] #npToggleBtn switches to Play label when paused', 'Воспроизвести', h.$('npToggleBtn').getAttribute('aria-label'));
    checkEq('[QW-FT-02] #npArtist renders appLabel alone when artist empty', 'YouTube Music', h.$('npArtist').textContent);

    // Clicking again while paused dispatches media_play
    mediaDef = null;
    h.fetchCalls.length = 0;
    await h.$('npToggleBtn').click();
    await h.flushMicrotasks();
    checkEq('[QW-FT-02] #npToggleBtn dispatches media_play when playing===false',
      JSON.stringify({ action: 'media_play' }), h.fetchCalls[0] && h.fetchCalls[0].body);
  },

  async 'QW-FT-03'({ html, scriptSrc, check, checkEq }) {
    const clock = { now: new Date(2026, 5, 1, 14, 5, 9, 0).getTime() };
    const FakeDate = makeFakeDateClass(clock);
    let bridgeErr = 'bridge_permission_denied';
    let balEligible = false;
    let failLite = false;

    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        clock.now += 42; // deterministic 42ms RTT
        return makeJsonResponse(200, sampleValidStatus({
          bridgeAvailable: false,
          bridgeError: bridgeErr,
          balEligible
        }));
      }
      if (c.url === '/api/status?scope=lite') {
        if (failLite) throw new Error('ECONNREFUSED');
        clock.now += 18;
        return makeJsonResponse(200, { ok: true, bridgeAvailable: false, socTempC: 58.0 });
      }
      return makeJsonResponse(200, { ok: true });
    }, { Date: FakeDate });
    await h.flushMicrotasks();

    // 1. bridgeError mapped through ERR_MAP on disabled tooltips
    const dpadOk = h.allElements.find(e => e.dataset.key === '23');
    check('[QW-FT-03] non-null bridgeError maps via ERR_MAP in disabled button title',
      dpadOk.title.includes('Нет прав доступа к root-мосту'), dpadOk.title);
    check('[QW-FT-03] #touchpad tooltip uses mapped bridgeError',
      h.$('touchpad').title.includes('Нет прав доступа к root-мосту'), h.$('touchpad').title);

    // 2. BAL warning pill when balEligible === false
    check('[QW-FT-03] balEligible=false renders BAL warning pill in #telHw',
      h.$('telHw').textContent.includes('Запуск из фона ограничен'), h.$('telHw').textContent);

    // 3. Freshness timestamp + RTT in #telFresh (outside #telHw)
    checkEq('[QW-FT-03] #telFresh renders HH:MM:SS · RTT мс', 'Обновлено 14:05:09 · 42 мс', h.$('telFresh').textContent);

    // 4. Null bridgeError falls back to bridge_fifo_missing & balEligible=true removes BAL pill
    bridgeErr = null;
    balEligible = true;
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    check('[QW-FT-03] null bridgeError falls back to bridge_fifo_missing',
      dpadOk.title.includes('remote.fifo'), dpadOk.title);
    check('[QW-FT-03] balEligible=true removes BAL warning pill in-place',
      !h.$('telHw').textContent.includes('Запуск из фона ограничен'));

    // 5. Offline banner includes staleness timestamp from lastSyncAtMs
    failLite = true;
    h.timers.fireAll(t => t.ms === 25000);
    await h.flushMicrotasks();
    check('[QW-FT-03] #offlineBannerTxt renders staleness timestamp HH:MM:SS',
      h.$('offlineBannerTxt').textContent.includes('14:05:09'), h.$('offlineBannerTxt').textContent);
  },

  async 'W5-1-F001'({ html, scriptSrc, check, checkEq }) {
    let srvCity = 'Москва';
    let srvMac = 'AA:BB:CC:DD:EE:FF';
    let srvWolName = 'Игровой ПК';
    let srvNightStart = 22;
    let srvNightEnd = 7;
    let failNextConfig = false;
    const configPosts = [];

    const h = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        return makeJsonResponse(200, sampleValidStatus({
          weatherCity: srvCity,
          wolMac: srvMac,
          wolName: srvWolName,
          nightStart: srvNightStart,
          nightEnd: srvNightEnd,
          backupUndoAvailable: true,
          hasBackupUndo: true
        }));
      }
      if (c.url === '/api/config') {
        const body = JSON.parse(c.body || '{}');
        configPosts.push(body);
        if (failNextConfig) {
          failNextConfig = false;
          return makeJsonResponse(500, { ok: false, error: 'internal_error' });
        }
        if (typeof body.nightStart === 'number') srvNightStart = body.nightStart;
        if (typeof body.nightEnd === 'number') srvNightEnd = body.nightEnd;
        if (typeof body.weatherCity === 'string') srvCity = body.weatherCity;
        if (typeof body.wolMac === 'string') srvMac = body.wolMac;
        if (typeof body.wolName === 'string') srvWolName = body.wolName;
        return makeJsonResponse(200, { ok: true });
      }
      if (c.url === '/api/backup/rollback') {
        srvNightStart = 21;
        srvNightEnd = 6;
        srvCity = 'Казань';
        return makeJsonResponse(200, { ok: true, result: 'backup_rolled_back', message: 'backup_rolled_back' });
      }
      return makeJsonResponse(200, { ok: true });
    });

    await h.flushMicrotasks();
    checkEq('[W5-1-F001] initial nightStart synced from server', '22', h.$('nightStartIn').value);
    checkEq('[W5-1-F001] initial nightEnd synced from server', '7', h.$('nightEndIn').value);

    // 1. User edits #nightStartIn -> tabs to #nightEndIn -> concurrent /api/status poll MUST NOT clobber #nightStartIn
    h.$('nightStartIn').focus();
    h.$('nightStartIn').value = '20';
    h.$('nightStartIn').dispatchEvent({ type: 'input', target: h.$('nightStartIn') });
    h.$('nightEndIn').focus();
    h.$('nightEndIn').value = '8';
    h.$('nightEndIn').dispatchEvent({ type: 'input', target: h.$('nightEndIn') });
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    checkEq('[W5-1-F001] poll while #nightEndIn focused preserves edited #nightStartIn', '20', h.$('nightStartIn').value);
    checkEq('[W5-1-F001] poll while #nightEndIn focused preserves edited #nightEndIn', '8', h.$('nightEndIn').value);

    // 2. Focus moves to #saveNightHoursBtn (blurring both inputs) + poll arrives BEFORE click -> draft still preserved
    h.$('saveNightHoursBtn').focus();
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    checkEq('[W5-1-F001] poll while #saveNightHoursBtn focused preserves #nightStartIn', '20', h.$('nightStartIn').value);
    checkEq('[W5-1-F001] poll while #saveNightHoursBtn focused preserves #nightEndIn', '8', h.$('nightEndIn').value);

    // 3. Failed save (500) preserves draft across subsequent polls so user can retry without losing edits
    failNextConfig = true;
    await h.$('saveNightHoursBtn').click();
    await h.flushMicrotasks();
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    checkEq('[W5-1-F001] failed save preserves #nightStartIn draft across poll', '20', h.$('nightStartIn').value);
    checkEq('[W5-1-F001] failed save preserves #nightEndIn draft across poll', '8', h.$('nightEndIn').value);

    // 4. Successful save posts {nightStart: 20, nightEnd: 8} and clears dirty so future TV-side updates sync normally
    configPosts.length = 0;
    await h.$('saveNightHoursBtn').click();
    await h.flushMicrotasks();
    checkEq('[W5-1-F001] save posted user nightStart=20', 20, configPosts[0] && configPosts[0].nightStart);
    checkEq('[W5-1-F001] save posted user nightEnd=8', 8, configPosts[0] && configPosts[0].nightEnd);
    srvNightStart = 23;
    srvNightEnd = 5;
    h.document.activeElement = h.document.body;
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    checkEq('[W5-1-F001] post-save remote nightStart update syncs cleanly', '23', h.$('nightStartIn').value);
    checkEq('[W5-1-F001] post-save remote nightEnd update syncs cleanly', '5', h.$('nightEndIn').value);

    // 5. Same dirty/save-button focus protection for #cityIn, #macIn, #wolNameIn
    h.$('cityIn').focus();
    h.$('cityIn').value = 'Сочи';
    h.$('cityIn').dispatchEvent({ type: 'input', target: h.$('cityIn') });
    h.$('saveCityBtn').focus();
    h.$('macIn').value = '11:22:33:44:55:66';
    h.$('macIn').dispatchEvent({ type: 'input', target: h.$('macIn') });
    h.$('wolNameIn').value = 'NAS-Box';
    h.$('wolNameIn').dispatchEvent({ type: 'input', target: h.$('wolNameIn') });
    await h.$('refreshBtn').click();
    await h.flushMicrotasks();
    checkEq('[W5-1-F001] poll preserves dirty #cityIn while #saveCityBtn focused', 'Сочи', h.$('cityIn').value);
    checkEq('[W5-1-F001] poll preserves dirty #macIn', '11:22:33:44:55:66', h.$('macIn').value);
    checkEq('[W5-1-F001] poll preserves dirty #wolNameIn', 'NAS-Box', h.$('wolNameIn').value);

    // 6. Backup rollback clears stale dirty flags so restored server values populate cleanly
    h.document.activeElement = h.document.body;
    await h.$('rollbackBackupBtn').click();
    await h.flushMicrotasks();
    await h.createdElements.filter(e => e.id === 'rollbackConfirmBtn').pop().click();
    await h.flushMicrotasks();
    checkEq('[W5-1-F001] backup rollback clears dirty #cityIn and syncs Казань', 'Казань', h.$('cityIn').value);
    checkEq('[W5-1-F001] backup rollback clears dirty #nightStartIn and syncs 21', '21', h.$('nightStartIn').value);
    checkEq('[W5-1-F001] backup rollback clears dirty #nightEndIn and syncs 6', '6', h.$('nightEndIn').value);

    // 7. Logout resets dirty state so next session syncs cleanly
    h.$('nightStartIn').value = '18';
    h.$('nightStartIn').dispatchEvent({ type: 'input', target: h.$('nightStartIn') });
    await h.$('logoutBtn').click();
    await h.flushMicrotasks();
    h.$('pinInput').value = '654321';
    await h.$('pinBtn').click();
    await h.flushMicrotasks();
    checkEq('[W5-1-F001] logout+relogin resets dirty #nightStartIn and syncs 21', '21', h.$('nightStartIn').value);

    // 8. In-flight POST /api/config concurrent user edit MUST keep dirty=true on 200 OK (REMED-R1-RACE-002)
    let pendingCfgDef = null;
    const hRace = mkAuth(html, scriptSrc, async c => {
      if (c.url === '/api/status') {
        return makeJsonResponse(200, sampleValidStatus({
          weatherCity: srvCity,
          wolMac: srvMac,
          wolName: srvWolName,
          nightStart: srvNightStart,
          nightEnd: srvNightEnd
        }));
      }
      if (c.url === '/api/config') {
        const body = JSON.parse(c.body || '{}');
        if (pendingCfgDef) {
          const d = pendingCfgDef;
          pendingCfgDef = null;
          await d.promise;
        }
        if (typeof body.weatherCity === 'string') srvCity = body.weatherCity;
        if (typeof body.wolMac === 'string') srvMac = body.wolMac;
        if (typeof body.wolName === 'string') srvWolName = body.wolName;
        if (typeof body.nightStart === 'number') srvNightStart = body.nightStart;
        if (typeof body.nightEnd === 'number') srvNightEnd = body.nightEnd;
        return makeJsonResponse(200, { ok: true });
      }
      return makeJsonResponse(200, { ok: true });
    });
    await hRace.flushMicrotasks();
    // 8a. Edit #cityIn to 'Сочи', start save (held pending), type 'Сочи-Адлер' & blur before 200 OK -> poll MUST keep 'Сочи-Адлер'
    hRace.$('cityIn').focus();
    hRace.$('cityIn').value = 'Сочи';
    hRace.$('cityIn').dispatchEvent({ type: 'input', target: hRace.$('cityIn') });
    const cityDef = deferred();
    pendingCfgDef = cityDef;
    const cityClickP = hRace.$('saveCityBtn').click();
    await hRace.flushMicrotasks();
    hRace.$('cityIn').value = 'Сочи-Адлер';
    hRace.$('cityIn').dispatchEvent({ type: 'input', target: hRace.$('cityIn') });
    hRace.document.activeElement = hRace.document.body;
    cityDef.resolve();
    await cityClickP;
    await hRace.flushMicrotasks();
    await hRace.$('refreshBtn').click();
    await hRace.flushMicrotasks();
    checkEq('[W5-1-F001] in-flight #cityIn edit survives 200 OK + follow-up poll', 'Сочи-Адлер', hRace.$('cityIn').value);
    // Saving the newer value with no further edits clears dirty so remote updates resume
    await hRace.$('saveCityBtn').click();
    await hRace.flushMicrotasks();
    srvCity = 'Томск';
    await hRace.$('refreshBtn').click();
    await hRace.flushMicrotasks();
    checkEq('[W5-1-F001] clean #cityIn save resumes remote sync', 'Томск', hRace.$('cityIn').value);

    // 8b. Edit #nightStartIn to '20', start save (held pending), edit to '19' & blur before 200 OK -> poll MUST keep '19'
    hRace.$('nightStartIn').value = '20';
    hRace.$('nightStartIn').dispatchEvent({ type: 'input', target: hRace.$('nightStartIn') });
    const nightDef = deferred();
    pendingCfgDef = nightDef;
    const nightClickP = hRace.$('saveNightHoursBtn').click();
    await hRace.flushMicrotasks();
    hRace.$('nightStartIn').value = '19';
    hRace.$('nightStartIn').dispatchEvent({ type: 'input', target: hRace.$('nightStartIn') });
    hRace.document.activeElement = hRace.document.body;
    nightDef.resolve();
    await nightClickP;
    await hRace.flushMicrotasks();
    await hRace.$('refreshBtn').click();
    await hRace.flushMicrotasks();
    checkEq('[W5-1-F001] in-flight #nightStartIn edit survives 200 OK + follow-up poll', '19', hRace.$('nightStartIn').value);

    // 8c. Same in-flight edit protection for #macIn and #wolNameIn
    hRace.$('macIn').value = '11:22:33:44:55:66';
    hRace.$('macIn').dispatchEvent({ type: 'input', target: hRace.$('macIn') });
    const macDef = deferred();
    pendingCfgDef = macDef;
    const macClickP = hRace.$('saveMacBtn').click();
    await hRace.flushMicrotasks();
    hRace.$('macIn').value = '22:33:44:55:66:77';
    hRace.$('macIn').dispatchEvent({ type: 'input', target: hRace.$('macIn') });
    hRace.document.activeElement = hRace.document.body;
    macDef.resolve();
    await macClickP;
    await hRace.flushMicrotasks();
    await hRace.$('refreshBtn').click();
    await hRace.flushMicrotasks();
    checkEq('[W5-1-F001] in-flight #macIn edit survives 200 OK + follow-up poll', '22:33:44:55:66:77', hRace.$('macIn').value);

    hRace.$('wolNameIn').value = 'NAS-1';
    hRace.$('wolNameIn').dispatchEvent({ type: 'input', target: hRace.$('wolNameIn') });
    const wolDef = deferred();
    pendingCfgDef = wolDef;
    const wolClickP = hRace.$('saveWolNameBtn').click();
    await hRace.flushMicrotasks();
    hRace.$('wolNameIn').value = 'NAS-2';
    hRace.$('wolNameIn').dispatchEvent({ type: 'input', target: hRace.$('wolNameIn') });
    hRace.document.activeElement = hRace.document.body;
    wolDef.resolve();
    await wolClickP;
    await hRace.flushMicrotasks();
    await hRace.$('refreshBtn').click();
    await hRace.flushMicrotasks();
    checkEq('[W5-1-F001] in-flight #wolNameIn edit survives 200 OK + follow-up poll', 'NAS-2', hRace.$('wolNameIn').value);
    checkEq('[W5-1-F001] #nightStartIn still untouched across unrelated saves', '19', hRace.$('nightStartIn').value);
  }
};

// Support --only=<ID> for secondary aliases as well
const ALIAS_MAP = {
  'UX-018': 'UX-011',
  'UX-019': 'UX-011',
  'UX-020': 'UX-011',
  'UX-021': 'UX-011',
  'QW-UI-01': 'UX-011'
};

export async function runWave42c2OnlyCase(id, ctx) {
  const key = ALIAS_MAP[id] || id;
  if (!Object.prototype.hasOwnProperty.call(WAVE42C2_CASES, key)) return false;
  await WAVE42C2_CASES[key](ctx);
  return true;
}

export async function runWave42c2A11yQwSuite(ctx) {
  for (const id of Object.keys(WAVE42C2_CASES)) {
    if (id === 'PROTO-006') continue; // already executed in QW-UI-06 during full run
    await WAVE42C2_CASES[id](ctx);
  }
}
