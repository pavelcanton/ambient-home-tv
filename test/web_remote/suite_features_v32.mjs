import {
  createHarness,
  deferred,
  makeBlobResponse,
  makeJsonResponse,
  makeRawTextResponse,
  padBytes,
  sampleValidStatus,
  walkTree
} from './web_remote_harness.mjs';

export async function runFeaturesV32Suite({ html, scriptSrc, check, checkEq }) {
  // === 8. v3.2.0 Features: Health Card, Unrooted Volume/Media, Touchpad, PC Keyboard, Launch Busy, Dock Editor, Backup, Screenshot, Reboot ===
  {
    // 8a. Extended HK1 Health Card (linkSpeedMbps, cpuGov, storage GB, thermal ok/warm/hot, TorrServe ON/OFF/omitted)
    {
      let curStatus = sampleValidStatus();
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async () => makeJsonResponse(200, curStatus)
      });
      await h.flushMicrotasks();
      check('health: telNet includes 433 Мбит/с', h.$('telNet').textContent.includes('433 Мбит/с'), h.$('telNet').textContent);
      check('health: telHw includes interactive · 1416 МГц', h.$('telHw').textContent.includes('interactive · 1416 МГц'), h.$('telHw').textContent);
      check('health: telHw includes storage GB (19.0/23.0 ГБ)', h.$('telHw').textContent.includes('19.0/23.0 ГБ'), h.$('telHw').textContent);
      check('health: telHw shows TorrServe: ВКЛ pill', h.$('telHw').textContent.includes('TorrServe: ВКЛ'), h.$('telHw').textContent);
      const findPill = substr => {
        let hit = null;
        walkTree(h.$('telHw'), c => { if (!hit && c.classList.contains('pill') && c.textContent.includes(substr)) hit = c; });
        return hit;
      };
      const findDirectPill = substr => Array.from(h.$('telHw').children).find(c => c.textContent.includes(substr));
      check('health: SoC 54.3°C gets direct pill ok class + OK label', !!(findDirectPill('SoC 54.3') && findDirectPill('SoC 54.3').classList.contains('ok') && findDirectPill('SoC 54.3').textContent.includes('OK')));
      check('health: TorrServe: ВКЛ gets pill ok class', !!(findPill('TorrServe: ВКЛ') && findPill('TorrServe: ВКЛ').classList.contains('ok')));

      curStatus = sampleValidStatus({ telemetry: Object.assign({}, curStatus.telemetry, { socTempC: 66.5, torrServeUp: false }) });
      await h.$('refreshBtn').click();
      await h.flushMicrotasks();
      check('health: SoC 66.5°C gets direct pill warm class + Тёплый', !!(findDirectPill('SoC 66.5') && findDirectPill('SoC 66.5').classList.contains('warm') && findDirectPill('SoC 66.5').textContent.includes('Тёплый')));
      check('health: TorrServe: ВЫКЛ rendered', h.$('telHw').textContent.includes('TorrServe: ВЫКЛ'));
      check('health: TorrServe: ВЫКЛ gets styled pill warn class', !!(findPill('TorrServe: ВЫКЛ') && findPill('TorrServe: ВЫКЛ').classList.contains('warn')));
      check('CSS defines .pill.warn rule', /\.pill\.warn\b[^{]*\{[^}]*color:var\(--warn\)/.test(html));

      curStatus = sampleValidStatus({ telemetry: Object.assign({}, curStatus.telemetry, { socTempC: 73.0, torrServeUp: null }) });
      await h.$('refreshBtn').click();
      await h.flushMicrotasks();
      check('health: SoC 73.0°C gets direct pill hot class + Горячий', !!(findDirectPill('SoC 73.0') && findDirectPill('SoC 73.0').classList.contains('hot') && findDirectPill('SoC 73.0').textContent.includes('Горячий')));
      check('health: torrServeUp=null hides TorrServe pill', !h.$('telHw').textContent.includes('TorrServe'));
    }

    // 8b. Unrooted Volume & Global Media (MUST work with bridgeAvailable === false!)
    {
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') {
            return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: false, volume: { level: 7, max: 15, muted: false } }));
          }
          return makeJsonResponse(200, { ok: true, message: 'volume_updated' });
        }
      });
      await h.flushMicrotasks();
      checkEq('unrooted volume: slider max=15', '15', String(h.$('volSlider').max));
      checkEq('unrooted volume: slider value=7', '7', String(h.$('volSlider').value));
      checkEq('unrooted volume: volVal text=7/15', '7/15', h.$('volVal').textContent);
      checkEq('unrooted volume: muteBtn aria-pressed=false', 'false', h.$('muteBtn').getAttribute('aria-pressed'));

      // Debounced slider input: rapid 8 -> 10 -> 12 fires ONLY 1 volume_set(12)
      h.fetchCalls.length = 0;
      for (const v of ['8', '10', '12']) {
        h.$('volSlider').value = v;
        h.$('volSlider').dispatchEvent({ type: 'input', target: h.$('volSlider') });
      }
      checkEq('volume input updates label immediately to 12/15', '12/15', h.$('volVal').textContent);
      checkEq('volume input debounced (0 immediate fetches)', 0, h.fetchCalls.length);
      h.timers.fireAll(t => t.ms === 180);
      await h.flushMicrotasks();
      checkEq('volume debounce sent exactly 1 request', 1, h.fetchCalls.length);
      checkEq('volume_set payload level=12', JSON.stringify({ action: 'volume_set', level: 12 }), h.fetchCalls[0].body);
      // Subsequent change with same level 12 does not duplicate
      h.$('volSlider').dispatchEvent({ type: 'change', target: h.$('volSlider') });
      await h.flushMicrotasks();
      checkEq('volume change with same level sends no duplicate', 1, h.fetchCalls.length);

      // Mute toggle while unrooted
      h.fetchCalls.length = 0;
      await h.$('muteBtn').click();
      await h.flushMicrotasks();
      checkEq('unrooted muteBtn sends volume_mute', JSON.stringify({ action: 'volume_mute' }), h.fetchCalls[0].body);
      checkEq('muteBtn toggles aria-pressed to true', 'true', h.$('muteBtn').getAttribute('aria-pressed'));

      // Media prev / play_pause / next while unrooted
      for (const act of ['media_prev', 'media_play_pause', 'media_next']) {
        h.fetchCalls.length = 0;
        const btn = h.allElements.find(e => e.dataset.act === act);
        await btn.click();
        await h.flushMicrotasks();
        checkEq(`unrooted ${act} sends POST /api/action`, JSON.stringify({ action: act }), h.fetchCalls[0].body);
      }
    }

    // 8c. D-pad / Couch Touchpad Switcher & Gestures + 8d. PC Keyboard Shortcuts
    {
      let bridgeFlag = true;
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: bridgeFlag }));
          return makeJsonResponse(200, { ok: true, message: 'ok' });
        }
      });
      await h.flushMicrotasks();

      // Switch to Touchpad & back
      await h.$('modePad').click();
      check('modePad shows padBox & hides dpadBox', !h.$('padBox').classList.contains('hidden') && h.$('dpadBox').classList.contains('hidden'));
      checkEq('modePad sets aria-selected=true', 'true', h.$('modePad').getAttribute('aria-selected'));

      // Swipes: right=22, left=21, down=20, up=19
      const pad = h.$('touchpad');
      for (const [dx, dy, expectedCode] of [[60, 0, 22], [-60, 0, 21], [0, 60, 20], [0, -60, 19]]) {
        h.fetchCalls.length = 0;
        pad.dispatchEvent({ type: 'pointerdown', clientX: 100, clientY: 100, button: 0 });
        pad.dispatchEvent({ type: 'pointerup', clientX: 100 + dx, clientY: 100 + dy, button: 0 });
        await h.flushMicrotasks();
        checkEq(`touchpad swipe (${dx},${dy}) -> key ${expectedCode}`, expectedCode, JSON.parse(h.fetchCalls[0].body).code);
      }

      // Single tap -> OK (23) after timer
      h.fetchCalls.length = 0;
      pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0, pointerId: 1 });
      pad.dispatchEvent({ type: 'pointerup', clientX: 52, clientY: 51, button: 0, pointerId: 1 });
      checkEq('touchpad calls setPointerCapture on pointerdown', 1, pad._capturedPointer);
      h.timers.fireAll(t => t.ms === 220);
      await h.flushMicrotasks();
      checkEq('touchpad single tap -> key 23 (OK)', 23, JSON.parse(h.fetchCalls[0].body).code);

      // Double tap -> ONLY Back (4), cancels OK (23)!
      h.fetchCalls.length = 0;
      pad.dispatchEvent({ type: 'pointerdown', clientX: 50, clientY: 50, button: 0 });
      pad.dispatchEvent({ type: 'pointerup', clientX: 50, clientY: 50, button: 0 });
      pad.dispatchEvent({ type: 'pointerdown', clientX: 51, clientY: 51, button: 0 });
      pad.dispatchEvent({ type: 'pointerup', clientX: 51, clientY: 51, button: 0 });
      h.timers.fireAll(t => t.ms === 220);
      await h.flushMicrotasks();
      checkEq('touchpad double tap sends exactly 1 request', 1, h.fetchCalls.length);
      checkEq('touchpad double tap -> key 4 (Back)', 4, JSON.parse(h.fetchCalls[0].body).code);

      await h.$('modeDpad').click();
      check('modeDpad restores dpadBox', !h.$('dpadBox').classList.contains('hidden') && h.$('padBox').classList.contains('hidden'));

      // PC Keyboard shortcuts (all mapped keys)
      h.document.activeElement = h.document.body;
      for (const [k, url, expected] of [
        ['ArrowUp', '/api/key', { code: 19 }],
        ['ArrowDown', '/api/key', { code: 20 }],
        ['ArrowLeft', '/api/key', { code: 21 }],
        ['ArrowRight', '/api/key', { code: 22 }],
        ['Enter', '/api/key', { code: 23 }],
        ['Backspace', '/api/key', { code: 4 }],
        ['Escape', '/api/key', { code: 4 }],
        [' ', '/api/action', { action: 'media_play_pause' }]
      ]) {
        h.fetchCalls.length = 0;
        let prevented = false;
        h.document.dispatchEvent({ type: 'keydown', key: k, preventDefault() { prevented = true; } });
        await h.flushMicrotasks();
        check(`kbd '${k}' calls preventDefault`, prevented);
        checkEq(`kbd '${k}' url`, url, h.fetchCalls[0] && h.fetchCalls[0].url);
        checkEq(`kbd '${k}' body`, JSON.stringify(expected), h.fetchCalls[0] && h.fetchCalls[0].body);
      }

      // Strictly ignored when focus is in <input>, <select>, or <textarea>
      for (const focusEl of [h.$('textInput'), h.$('sleepSel'), h.document.createElement('textarea')]) {
        h.document.activeElement = focusEl;
        h.fetchCalls.length = 0;
        let prevented = false;
        h.document.dispatchEvent({ type: 'keydown', key: 'ArrowUp', preventDefault() { prevented = true; } });
        h.document.dispatchEvent({ type: 'keydown', key: ' ', preventDefault() { prevented = true; } });
        await h.flushMicrotasks();
        checkEq(`kbd ignored inside <${focusEl.tagName}>`, 0, h.fetchCalls.length);
        checkEq(`kbd does not preventDefault inside <${focusEl.tagName}>`, false, prevented);
      }
      h.document.activeElement = h.document.body;

      // Toggle PC shortcuts OFF -> 0 requests
      await h.$('kbdToggle').click();
      checkEq('kbdToggle OFF sets aria-pressed=false', 'false', h.$('kbdToggle').getAttribute('aria-pressed'));
      h.fetchCalls.length = 0;
      h.document.dispatchEvent({ type: 'keydown', key: 'ArrowUp', preventDefault() {} });
      await h.flushMicrotasks();
      checkEq('kbd OFF sends 0 requests', 0, h.fetchCalls.length);

      // Re-enable kbd & switch to bridgeAvailable=false: ArrowUp ignored, Space still fires media_play_pause, Touchpad ignored
      await h.$('kbdToggle').click();
      bridgeFlag = false;
      await h.$('refreshBtn').click();
      await h.flushMicrotasks();
      h.fetchCalls.length = 0;
      h.document.dispatchEvent({ type: 'keydown', key: 'ArrowUp', preventDefault() {} });
      pad.dispatchEvent({ type: 'pointerdown', clientX: 10, clientY: 10, button: 0 });
      pad.dispatchEvent({ type: 'pointerup', clientX: 90, clientY: 10, button: 0 });
      await h.flushMicrotasks();
      checkEq('bridge=false ignores ArrowUp & Touchpad', 0, h.fetchCalls.length);
      h.document.dispatchEvent({ type: 'keydown', key: ' ', preventDefault() {} });
      await h.flushMicrotasks();
      checkEq('bridge=false still allows Space -> media_play_pause', JSON.stringify({ action: 'media_play_pause' }), h.fetchCalls[0] && h.fetchCalls[0].body);
    }

    // 8e. Launch withBusy Double-Tap Guard & Dock Editor (allApps + fallback + self-hide protection)
    {
      const launchDef = deferred();
      let statusPayload = sampleValidStatus({ bridgeAvailable: false });
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, statusPayload);
          if (call.url === '/api/launch') return await launchDef.promise;
          if (call.url === '/api/dock') return makeJsonResponse(200, { ok: true, message: 'dock_updated' });
          return makeJsonResponse(200, { ok: true });
        }
      });
      await h.flushMicrotasks();

      // Double-tap Launch button -> strictly 1 request (fixes v3.1 bug!)
      const launchBtn = h.$('appsBox').children[0].children[0];
      h.fetchCalls.length = 0;
      const lp = launchBtn.click();
      await h.flushMicrotasks();
      checkEq('launchBtn disabled while in-flight (withBusy)', true, launchBtn.disabled);
      await launchBtn.click();
      checkEq('double-tap launchBtn sent ONLY 1 /api/launch', 1, h.fetchCalls.length);
      launchDef.resolve(makeJsonResponse(200, { ok: true, message: 'launched' }));
      await lp;
      await h.flushMicrotasks();
      checkEq('launchBtn re-enabled after settle', false, launchBtn.disabled);

      // Open Dock Editor (works unrooted!)
      await h.$('toggleDockEdit').click();
      check('dockEditor visible & appsBox hidden', !h.$('dockEditor').classList.contains('hidden') && h.$('appsBox').classList.contains('hidden'));
      const rows = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
      checkEq('dockEditor rendered 4 allApps rows', 4, rows.length);
      // Row 0 (SmartTube, only pinned): upBtn AND dnBtn both disabled (partition boundary V-04!)
      checkEq('dock row 0 (sole pinned) upBtn & dnBtn disabled', true, rows[0].children[2].disabled && rows[0].children[3].disabled);
      // Row 1 (Kinopoisk, first unpinned): upBtn disabled (boundary), dnBtn enabled
      checkEq('dock row 1 (first unpinned) upBtn disabled & dnBtn enabled', true, rows[1].children[2].disabled && !rows[1].children[3].disabled);
      // Row 2 (Ambient Home, last unpinned): upBtn enabled, dnBtn disabled, hide disabled!
      checkEq('dock row 2 (last unpinned) upBtn enabled & dnBtn disabled', true, !rows[2].children[2].disabled && rows[2].children[3].disabled);
      checkEq('com.will.ambienthome hide button disabled', true, rows[2].children[4].disabled);
      // Row 3 (HiddenApp, hidden=true): pinBtn, upBtn, dnBtn ALL disabled (V-04!)
      checkEq('dock hidden row disables pin, up & down buttons', true, rows[3].children[1].disabled && rows[3].children[2].disabled && rows[3].children[3].disabled);
      h.fetchCalls.length = 0;
      await rows[2].children[4].click();
      await rows[3].children[1].click();
      await rows[3].children[2].click();
      await rows[3].children[3].click();
      checkEq('clicking disabled ambienthome hide & hidden pin/up/down sends 0 requests', 0, h.fetchCalls.length);

      // Unpin row 0 -> POST /api/dock {op:'unpin', package:'org.smarttube.stable'}
      h.fetchCalls.length = 0;
      await rows[0].children[1].click();
      await h.flushMicrotasks();
      checkEq('dock unpin payload', JSON.stringify({ op: 'unpin', package: 'org.smarttube.stable' }), h.fetchCalls[0].body);
      check('dock success toast', h.$('toast').textContent.includes('Dock обновлён'), h.$('toast').textContent);

      // Move row 2 up -> POST /api/dock {op:'move', package:'com.will.ambienthome', direction:'up'}
      const rows2 = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
      h.fetchCalls.length = 0;
      await rows2[2].children[2].click();
      await h.flushMicrotasks();
      checkEq('dock move up payload', JSON.stringify({ op: 'move', package: 'com.will.ambienthome', direction: 'up' }), h.fetchCalls[0].body);

      // Move row 1 down -> POST /api/dock {op:'move', package:'ru.kinopoisk.tv', direction:'down'}
      const rows3 = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
      h.fetchCalls.length = 0;
      await rows3[1].children[3].click();
      await h.flushMicrotasks();
      checkEq('dock move down payload', JSON.stringify({ op: 'move', package: 'ru.kinopoisk.tv', direction: 'down' }), h.fetchCalls[0].body);

      // Unhide row 3 -> POST /api/dock {op:'unhide', package:'com.hidden.app'}
      const rows4 = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
      h.fetchCalls.length = 0;
      await rows4[3].children[4].click();
      await h.flushMicrotasks();
      checkEq('dock unhide payload', JSON.stringify({ op: 'unhide', package: 'com.hidden.app' }), h.fetchCalls[0].body);

      // Fallback to data.apps when data.allApps is absent
      statusPayload = sampleValidStatus({ allApps: undefined });
      await h.$('refreshBtn').click();
      await h.flushMicrotasks();
      const fallbackRows = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
      checkEq('dockEditor falls back to data.apps (2 rows)', 2, fallbackRows.length);
    }

    // 8f. JSON Backup Export & Import (<= 64 KB)
    {
      const sampleBackupJson = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } }, null, 2);
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
          if (call.url === '/api/backup' && call.method === 'GET') return makeRawTextResponse(200, sampleBackupJson);
          if (call.url === '/api/backup' && call.method === 'POST') return makeJsonResponse(200, { ok: true, message: 'backup_restored' });
          return makeJsonResponse(200, { ok: true });
        }
      });
      await h.flushMicrotasks();

      // Export
      h.fetchCalls.length = 0;
      await h.$('exportBtn').click();
      await h.flushMicrotasks();
      checkEq('export GET /api/backup', 'GET /api/backup', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
      checkEq('export sent X-Auth-Token', '739104', h.fetchCalls[0].headers['X-Auth-Token']);
      checkEq('export triggered download ambient_home_backup.json', 'ambient_home_backup.json', h.downloadClicks[0] && h.downloadClicks[0].download);
      h.timers.fireAll(t => t.ms === 1000);
      check('export revoked Blob ObjectURL', h.revokedUrls.length >= 1);

      // Import rejections: empty, >256KB, invalid JSON -> 0 fetches
      h.fetchCalls.length = 0;
      for (const badBackup of [
        { name: 'empty.json', size: 0, async text() { return ''; } },
        { name: 'huge.json', size: 262145, async text() { return '{}'; } },
        { name: 'broken.json', size: 10, async text() { return '{bad json'; } },
        { name: 'arr.json', size: 5, async text() { return '[1,2]'; } }
      ]) {
        h.$('backupFile').files = [badBackup];
        h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
        await h.flushMicrotasks();
      }
      checkEq('invalid backup files sent 0 fetches', 0, h.fetchCalls.length);

      // Valid import <= 256KB runs read-only dryRun=1 preview (0 mutating POSTs) -> confirm sends POST /api/backup
      h.fetchCalls.length = 0;
      h.$('backupFile').files = [{ name: 'ambient_home_backup.json', size: sampleBackupJson.length, async text() { return sampleBackupJson; } }];
      h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
      await h.flushMicrotasks();
      check('valid backup opens preview confirm modal (0 immediate mutating POSTs)',
        !h.$('modalBg').classList.contains('hidden') && h.fetchCalls.filter(c => c.url === '/api/backup').length === 0 && h.$('modalBody').textContent.includes('ambient_home_backup.json'));
      const bConfirm = h.createdElements.filter(e => e.id === 'backupConfirmBtn').pop();
      await bConfirm.click();
      await h.flushMicrotasks();
      const impCall = h.fetchCalls.find(c => c.url === '/api/backup');
      checkEq('import POST /api/backup', 'POST /api/backup', impCall ? `${impCall.method} ${impCall.url}` : '');
      checkEq('import sent exact JSON body', sampleBackupJson, impCall && impCall.body);
      check('import toast localized', h.$('toast').textContent.includes('Настройки восстановлены из бэкапа'), h.$('toast').textContent);
    }

    // 8g. Screenshot Modal (ObjectURL revoke on close!) & Reboot Double-Confirm Modal + 8h. All New Error/OK Codes
    {
      let nextShotResp = makeBlobResponse(200, new Uint8Array([0x89,0x50,0x4E,0x47,0x0D,0x0A,0x1A,0x0A]), 'image/png');
      let nextActResp = makeJsonResponse(200, { ok: true, message: 'reboot_sent' });
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
          if (call.url === '/api/screenshot') return nextShotResp;
          return nextActResp;
        }
      });
      await h.flushMicrotasks();

      // Screenshot modal opens, creates ObjectURL, downloads PNG, revokes ObjectURL on close!
      h.fetchCalls.length = 0;
      await h.$('shotBtn').click();
      await h.flushMicrotasks();
      checkEq('shotBtn GET /api/screenshot', 'GET /api/screenshot', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
      checkEq('shotBtn sent X-Auth-Token', '739104', h.fetchCalls[0].headers['X-Auth-Token']);
      check('screenshot modal opened', !h.$('modalBg').classList.contains('hidden'));
      checkEq('screenshot modal created 0 innerHTML violations', 0, h.securityLog.length);
      const shotUrl = Array.from(h.createdUrls.keys())[0];
      check('screenshot created Blob ObjectURL', !!shotUrl);
      const shotDl = h.createdElements.find(e => e.id === 'shotDlBtn');
      await shotDl.click();
      check('screenshot download clicked .png', !!(h.downloadClicks[0] && h.downloadClicks[0].download.endsWith('.png')));
      const modalClose = h.createdElements.find(e => e.id === 'modalCloseBtn');
      await modalClose.click();
      check('closing screenshot modal hides modalBg', h.$('modalBg').classList.contains('hidden'));
      check('closing screenshot modal revoked ObjectURL', h.revokedUrls.includes(shotUrl));

      // Reboot two-step modal: open -> cancel (0 fetches); open -> confirm (exact payload!)
      h.fetchCalls.length = 0;
      await h.$('rebootBtn').click();
      await h.flushMicrotasks();
      check('rebootBtn opens confirmation modal', !h.$('modalBg').classList.contains('hidden'));
      checkEq('rebootBtn first click sends 0 requests', 0, h.fetchCalls.length);
      const rCancel = h.createdElements.find(e => e.id === 'rebootCancelBtn');
      await rCancel.click();
      check('reboot cancel closes modal with 0 fetches', h.$('modalBg').classList.contains('hidden') && h.fetchCalls.length === 0);

      await h.$('rebootBtn').click();
      const rConfirm = h.createdElements.filter(e => e.id === 'rebootConfirmBtn').pop();
      await rConfirm.click();
      await h.flushMicrotasks();
      checkEq('reboot confirm POST /api/action', 'POST /api/action', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
      checkEq('reboot confirm exact payload', JSON.stringify({ action: 'reboot', confirm: 'REBOOT' }), h.fetchCalls[0].body);
      check('reboot_sent Russian toast', h.$('toast').textContent.includes('Команда перезагрузки отправлена'), h.$('toast').textContent);
      check('reboot shows reconnecting banner', !h.$('rebootBanner').classList.contains('hidden'));

      // All new ERR_MAP & OK_MAP Russian localizations
      for (const [errCode, expectedSub] of [
        ['confirm_required', 'подтверждение'],
        ['invalid_backup', 'резервной копии'],
        ['invalid_dock_op', 'Dock'],
        ['screenshot_timeout', 'Таймаут'],
        ['screenshot_failed', 'скриншот']
      ]) {
        nextActResp = makeJsonResponse(400, { ok: false, error: errCode });
        await h.$('nightBtn').click();
        await h.flushMicrotasks();
        check(`ERR_MAP['${errCode}'] localized`, h.$('toast').textContent !== errCode && h.$('toast').textContent.includes(expectedSub), h.$('toast').textContent);
      }
      for (const [okCode, expectedSub] of [
        ['volume_updated', 'Громкость'],
        ['saved_switched_all', 'источник'],
        ['reboot_sent', 'перезагрузки'],
        ['backup_restored', 'бэкапа'],
        ['dock_updated', 'Dock']
      ]) {
        nextActResp = makeJsonResponse(200, { ok: true, message: okCode });
        await h.$('nightBtn').click();
        await h.flushMicrotasks();
        check(`OK_MAP['${okCode}'] localized`, h.$('toast').textContent !== okCode && h.$('toast').textContent.includes(expectedSub), h.$('toast').textContent);
      }

      // Prototype-key safety: 'toString' / 'constructor' must NEVER leak '[native code]'
      nextActResp = makeJsonResponse(400, { ok: false, error: 'toString' });
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      check('ERR_MAP immune to Object.prototype keys', !h.$('toast').textContent.includes('native code'), h.$('toast').textContent);
      nextActResp = makeJsonResponse(200, { ok: true, message: 'constructor' });
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      check('OK_MAP immune to Object.prototype keys', !h.$('toast').textContent.includes('native code'), h.$('toast').textContent);

      // Screenshot server error shows Russian toast & keeps modal hidden
      nextShotResp = makeJsonResponse(504, { ok: false, error: 'screenshot_timeout' });
      await h.$('shotBtn').click();
      await h.flushMicrotasks();
      check('screenshot_timeout keeps modal hidden', h.$('modalBg').classList.contains('hidden'));
      check('screenshot_timeout shows localized toast', h.$('toast').textContent.includes('Таймаут'), h.$('toast').textContent);

      // Screenshot client fetch timeout MUST be 15000ms (covers 8s RK3528 screencap + Wi-Fi PNG transfer)
      {
        const hShotTo = createHarness(html, scriptSrc, {
          initialStorage: { ambient_home_pin_v3: '739104' },
          fetchHandler: async (call) => {
            if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
            if (call.url === '/api/screenshot') {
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
            return makeJsonResponse(200, { ok: true });
          }
        });
        await hShotTo.flushMicrotasks();
        const shotP = hShotTo.$('shotBtn').click();
        await hShotTo.flushMicrotasks();
        const shotTimers = hShotTo.timers.list().map(t => t.ms);
        check('shotBtn schedules exact 15000ms abort timeout', shotTimers.includes(15000), `timers=${JSON.stringify(shotTimers)}`);
        checkEq('shotBtn disabled while screenshot in-flight', true, hShotTo.$('shotBtn').disabled);
        hShotTo.timers.fireAll(t => t.ms === 15000);
        await shotP;
        await hShotTo.flushMicrotasks();
        checkEq('shotBtn re-enabled after 15000ms timeout', false, hShotTo.$('shotBtn').disabled);
        check('shotBtn 15000ms timeout shows request_timeout toast', hShotTo.$('toast').textContent.includes('время ожидания'), hShotTo.$('toast').textContent);
        check('shotBtn 15000ms timeout keeps modal hidden', hShotTo.$('modalBg').classList.contains('hidden'));
      }

      // Escape while screenshot modal open revokes ObjectURL & sends 0 /api/key Back requests
      nextShotResp = makeBlobResponse(200, new Uint8Array([0x89,0x50,0x4E,0x47,0x0D,0x0A,0x1A,0x0A]), 'image/png');
      await h.$('shotBtn').click();
      await h.flushMicrotasks();
      const shotUrl2 = Array.from(h.createdUrls.keys()).pop();
      h.fetchCalls.length = 0;
      h.document.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {} });
      await h.flushMicrotasks();
      check('Escape closes screenshot modal & revokes ObjectURL', h.$('modalBg').classList.contains('hidden') && h.revokedUrls.includes(shotUrl2));
      checkEq('Escape while modal open sends 0 TV key requests', 0, h.fetchCalls.length);

      // Logout while screenshot modal open & pending volume/touchpad timers -> revokes ObjectURL & cancels timers (0 orphaned requests)
      await h.$('shotBtn').click();
      await h.flushMicrotasks();
      const shotUrl3 = Array.from(h.createdUrls.keys()).pop();
      h.$('volSlider').value = '5';
      h.$('volSlider').dispatchEvent({ type: 'input', target: h.$('volSlider') });
      h.$('touchpad').dispatchEvent({ type: 'pointerdown', clientX: 10, clientY: 10, button: 0 });
      h.$('touchpad').dispatchEvent({ type: 'pointerup', clientX: 10, clientY: 10, button: 0 });
      h.fetchCalls.length = 0;
      await h.$('logoutBtn').click();
      h.timers.fireAll();
      await h.flushMicrotasks();
      check('logout closes modal & revokes ObjectURL', h.$('modalBg').classList.contains('hidden') && h.revokedUrls.includes(shotUrl3));
      checkEq('logout cancels pending volume & touchpad timers -> 0 orphaned fetches', 0, h.fetchCalls.length);
    }

    // 8i. Hostile volume fields never corrupt slider or throw
    {
      const h = createHarness(html, scriptSrc, {
        initialStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async () => makeJsonResponse(200, sampleValidStatus({ volume: { level: null, max: -5, muted: 'bad' } }))
      });
      await h.flushMicrotasks();
      checkEq('hostile volume keeps sane max=15', '15', String(h.$('volSlider').max));
      check('hostile volume never renders NaN/null', !h.$('volVal').textContent.includes('NaN') && !h.$('volVal').textContent.includes('null'));
    }
  }

  // === 9. v3.2.1 Crystal Clean: WCAG Keyboard/Focus-Trap, Session PIN, Dock/canForceStop, OpenURL, Sleep/Night/AFR, Preview, Visibility Lite Poll ===
  {
    // 9a. WCAG 2.1.1 keyboard guard on interactive elements + PC hotkeys + tablist arrows + WCAG 2.4.3 modal focus-trap
    {
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
          return makeJsonResponse(200, { ok: true, result: 'volume_muted' });
        }
      });
      await h.flushMicrotasks();

      // Enter & Space on <button>, <a>, <summary>, [role=tab] MUST NOT be hijacked (V-12)
      const interactiveEls = [
        h.$('nightBtn'),
        h.document.createElement('a'),
        h.document.createElement('summary'),
        h.$('modeDpad')
      ];
      for (const el of interactiveEls) {
        h.document.activeElement = el;
        h.fetchCalls.length = 0;
        let prevented = false;
        h.document.dispatchEvent({ type: 'keydown', key: 'Enter', preventDefault() { prevented = true; } });
        h.document.dispatchEvent({ type: 'keydown', key: ' ', preventDefault() { prevented = true; } });
        await h.flushMicrotasks();
        checkEq(`V-12: Enter/Space NOT hijacked on <${el.tagName}>`, 0, h.fetchCalls.length);
        checkEq(`V-12: preventDefault false on <${el.tagName}>`, false, prevented);
      }

      // PC hotkeys +, -, m, h when focus on body
      h.document.activeElement = h.document.body;
      h.fetchCalls.length = 0;
      h.document.dispatchEvent({ type: 'keydown', key: '+', preventDefault() {} });
      await h.flushMicrotasks();
      checkEq('PC hotkey + sends volume_step +1', JSON.stringify({ action: 'volume_step', delta: 1 }), h.fetchCalls[0] && h.fetchCalls[0].body);

      h.fetchCalls.length = 0;
      h.document.dispatchEvent({ type: 'keydown', key: '-', preventDefault() {} });
      await h.flushMicrotasks();
      checkEq('PC hotkey - sends volume_step -1', JSON.stringify({ action: 'volume_step', delta: -1 }), h.fetchCalls[0] && h.fetchCalls[0].body);

      h.fetchCalls.length = 0;
      h.document.dispatchEvent({ type: 'keydown', key: 'h', preventDefault() {} });
      await h.flushMicrotasks();
      checkEq('PC hotkey h sends key 3 (Home)', JSON.stringify({ code: 3 }), h.fetchCalls[0] && h.fetchCalls[0].body);

      h.fetchCalls.length = 0;
      h.document.dispatchEvent({ type: 'keydown', key: 'm', preventDefault() {} });
      await h.flushMicrotasks();
      checkEq('PC hotkey m triggers volume_mute', JSON.stringify({ action: 'volume_mute' }), h.fetchCalls[0] && h.fetchCalls[0].body);
      check('volume_mute honest toast shows Звук выключен & muteBtn gets .danger', h.$('toast').textContent.includes('Звук выключен') && h.$('muteBtn').classList.contains('danger'));

      // Tablist ArrowRight switches D-pad -> Touchpad and moves focus
      h.$('modeDpad').focus();
      h.$('modeDpad').dispatchEvent({ type: 'keydown', key: 'ArrowRight', preventDefault() {} });
      check('V-34: tablist ArrowRight selects Touchpad & moves focus', h.$('modePad').getAttribute('aria-selected') === 'true' && h.document.activeElement === h.$('modePad'));

      // Modal WCAG focus-trap (V-13): save opener, inert header/main, focus Cancel, wrap Tab/Shift+Tab, restore opener!
      h.$('rebootBtn').focus();
      await h.$('rebootBtn').click();
      check('V-13: openModal sets inert=true on header & main', h.$('appHeader').inert === true && h.$('appMain').inert === true);
      check('V-13: openModal focuses safe Cancel button', h.document.activeElement && h.document.activeElement.id === 'rebootCancelBtn');
      const rCancel = h.document.activeElement;
      const rConfirm = h.createdElements.filter(e => e.id === 'rebootConfirmBtn').pop();
      // Shift+Tab from first wraps to last
      let tabPrev = false;
      h.document.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: true, preventDefault() { tabPrev = true; } });
      check('V-13: Shift+Tab wraps from first to last modal button', tabPrev && h.document.activeElement === rConfirm);
      // Tab from last wraps back to first
      tabPrev = false;
      h.document.dispatchEvent({ type: 'keydown', key: 'Tab', shiftKey: false, preventDefault() { tabPrev = true; } });
      check('V-13: Tab wraps from last to first modal button', tabPrev && h.document.activeElement === rCancel);
      await rCancel.click();
      check('V-13: closeModal clears inert & restores opener focus', h.$('appHeader').inert === false && h.$('appMain').inert === false && h.document.activeElement === h.$('rebootBtn'));
    }

    // 9b. Remember-me PIN persistence + space-stripped 6-digit auto-submit + endpoint-aware 413 + screenshot_rate_limited + snake_case filter
    {
      let nextShot = makeJsonResponse(429, { ok: false, error: 'screenshot_rate_limited' });
      let nextBackup = makeRawTextResponse(413, 'Payload Too Large');
      let nextWp = makeRawTextResponse(413, 'Payload Too Large');
      let nextAct = makeJsonResponse(400, { ok: false, error: 'some_weird_raw_code' });
      const h = createHarness(html, scriptSrc, {
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus());
          if (call.url === '/api/screenshot') return nextShot;
          if (call.url === '/api/backup') return nextBackup;
          if (call.url === '/api/wallpaper') return nextWp;
          return nextAct;
        }
      });
      h.$('rememberPin').checked = true;
      h.$('pinInput').value = '482 917';
      h.$('pinInput').dispatchEvent({ type: 'input', target: h.$('pinInput') });
      checkEq('pinInput sanitizes spaces to 482917', '482917', h.$('pinInput').value);
      h.timers.fireAll(t => t.ms === 250);
      await h.flushMicrotasks();
      check('6-digit input auto-submits after 250ms & logs in', !h.$('appWrap').classList.contains('hidden'));
      checkEq('rememberPin checked persists PIN in both sessionStorage & localStorage', '482917', h.lsBacking.get('ambient_home_pin_v3'));
      checkEq('rememberPin checked also persists PIN in sessionStorage', '482917', h.ssBacking.get('ambient_home_pin_v3'));

      // V-15: 429 screenshot_rate_limited shows 2s message (NOT 15s PIN lockout!)
      await h.$('shotBtn').click();
      await h.flushMicrotasks();
      check('V-15: 429 screenshot_rate_limited shows 2-sec cooldown message', h.$('toast').textContent.includes('2 секунды') && !h.$('toast').textContent.includes('15 секунд'), h.$('toast').textContent);

      // T1-3.3: unknown raw snake_case code never leaks raw identifier
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      check('T1-3.3: raw snake_case error code filtered out', !h.$('toast').textContent.includes('some_weird_raw_code'), h.$('toast').textContent);

      // V-31: endpoint-aware 413 for /api/backup (256 КБ) vs /api/wallpaper (10 МБ)
      const validBk = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } });
      h.$('backupFile').files = [{ name: 'b.json', size: validBk.length, async text() { return validBk; } }];
      h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
      await h.flushMicrotasks();
      await h.createdElements.filter(e => e.id === 'backupConfirmBtn').pop().click();
      await h.flushMicrotasks();
      check('V-31: /api/backup 413 mentions 256 КБ (not 10 МБ)', h.$('toast').textContent.includes('256 КБ'), h.$('toast').textContent);

      const jpgBuf = padBytes([0xFF, 0xD8, 0xFF, 0xE0], 64);
      h.$('wpFile').files = [{ name: 'w.jpg', size: 64, async arrayBuffer() { return jpgBuf; } }];
      await h.$('wpUploadBtn').click();
      await h.flushMicrotasks();
      check('V-31: /api/wallpaper 413 mentions 10 МБ', h.$('toast').textContent.includes('10 МБ'), h.$('toast').textContent);
    }

    // 9c. Dock changed:false silent, Hide Undo, Reset includeHidden, canForceStop:false & SELF_PKG, appSearch & empty state
    {
      let dockResp = { ok: true, changed: false, message: 'dock_updated' };
      let statusOverrides = {
        bridgeAvailable: true,
        torrServeInstalled: false,
        apps: [
          { package: 'org.smarttube.stable', label: 'SmartTube', virtual: false, canForceStop: true },
          { package: 'com.will.ambienthome', label: 'Ambient Home', virtual: false, canForceStop: false },
          { package: 'com.android.systemui', label: 'SystemUI', virtual: false, canForceStop: false }
        ]
      };
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus(statusOverrides));
          if (call.url === '/api/dock') return makeJsonResponse(200, dockResp);
          return makeJsonResponse(200, { ok: true, message: 'app_info' });
        }
      });
      await h.flushMicrotasks();

      // T1-3.5: torrServeInstalled: false hides TorrServe pill even when torrServeUp is boolean
      check('torrServeInstalled=false hides TorrServe pill', !h.$('telHw').textContent.includes('TorrServe'));

      // V-23: SELF_PKG and canForceStop=false MUST omit kill button ✕ (keep launch + info = 2 buttons)
      checkEq('canForceStop=true app has 3 buttons (launch+info+kill)', 3, h.$('appsBox').children[0].children.length);
      checkEq('SELF_PKG Ambient Home omits kill button (2 buttons)', 2, h.$('appsBox').children[1].children.length);
      checkEq('canForceStop=false SystemUI omits kill button (2 buttons)', 2, h.$('appsBox').children[2].children.length);

      // Unrooted/rooted ℹ button sends app_info
      h.fetchCalls.length = 0;
      await h.$('appsBox').children[0].children[1].click();
      await h.flushMicrotasks();
      checkEq('info button sends app_info action', JSON.stringify({ action: 'app_info', package: 'org.smarttube.stable' }), h.fetchCalls[0] && h.fetchCalls[0].body);

      // Live #appSearch filter & no-match empty state
      h.$('appSearch').value = 'smart';
      h.$('appSearch').dispatchEvent({ type: 'input', target: h.$('appSearch') });
      checkEq('appSearch filters appsBox to 1 match', 1, h.$('appsBox').children.length);
      h.$('appSearch').value = 'nonexistent_xyz';
      h.$('appSearch').dispatchEvent({ type: 'input', target: h.$('appSearch') });
      check('appSearch 0 matches renders empty state', h.$('appsBox').textContent.includes('ничего не найдено'));
      h.$('appSearch').value = '';
      h.$('appSearch').dispatchEvent({ type: 'input', target: h.$('appSearch') });

      // All-hidden apps empty state (V-44)
      statusOverrides = Object.assign({}, statusOverrides, { apps: [] });
      await h.$('refreshBtn').click();
      await h.flushMicrotasks();
      check('V-44: 0 visible apps renders empty state with Вернуть скрытые button', h.$('appsBox').textContent.includes('Вернуть скрытые'));

      // V-04: Dock changed:false does NOT show "Dock обновлён" toast
      await h.$('toggleDockEdit').click();
      h.$('toast').style.display = 'none';
      h.$('toast').textContent = '';
      const rows = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
      await rows[1].children[3].click();
      await h.flushMicrotasks();
      check('V-04: dock changed=false suppresses Dock обновлён toast', !h.$('toast').textContent.includes('Dock обновлён'), h.$('toast').textContent);

      // T1-3.9: Hide app shows Undo toast -> clicking Отменить sends unhide
      dockResp = { ok: true, changed: true, message: 'dock_updated' };
      const rowsH = Array.from(h.$('dockEditor').children).filter(c => c.classList.contains('dock-row'));
      await rowsH[1].children[4].click();
      await h.flushMicrotasks();
      const undoBtn = Array.from(h.$('toast').children).find(c => c.tagName === 'BUTTON');
      check('dock hide shows Undo button in toast', !!(undoBtn && undoBtn.textContent === 'Отменить'));
      h.fetchCalls.length = 0;
      await undoBtn.click();
      await h.flushMicrotasks();
      checkEq('dock Undo click sends unhide', JSON.stringify({ op: 'unhide', package: 'ru.kinopoisk.tv' }), h.fetchCalls[0] && h.fetchCalls[0].body);

      // T1-3.4: Reset Dock modal checkbox includeHidden: false -> true
      const resetBtn = Array.from(h.$('dockEditor').children).pop().children[0];
      await resetBtn.click();
      check('Reset Dock opens confirm modal (0 window.confirm)', !h.$('modalBg').classList.contains('hidden') && h.confirmCalls.length === 0);
      const incChk = h.createdElements.filter(e => e.id === 'resetIncludeHidden').pop();
      checkEq('resetIncludeHidden unchecked by default', false, incChk.checked);
      incChk.checked = true;
      h.fetchCalls.length = 0;
      await h.createdElements.filter(e => e.id === 'confirmOkBtn').pop().click();
      await h.flushMicrotasks();
      checkEq('Reset Dock sends includeHidden:true when checked', JSON.stringify({ op: 'reset', includeHidden: true }), h.fetchCalls[0] && h.fetchCalls[0].body);
    }

    // 9d. open_url, unrooted copied_only + 5 recent chips, Now Playing, Sleep sync + sleepHdmiOff, Night 3-pos, AFR active, WP 16:9 preview, HDMI sleep confirm, Visibility 25s ?scope=lite & reduced-motion
    {
      let statusData = sampleValidStatus({
        bridgeAvailable: true,
        activeDisplayFps: 24,
        nightMode: 'AUTO',
        nightActive: true,
        sleepActive: true,
        sleepRemainingSec: 1750,
        sleepHdmiOff: true,
        clockStyle: 'CINEMA',
        wallpaperLocked: true,
        nowPlaying: { active: true, playing: true, title: 'Interstellar OST', artist: 'Hans Zimmer', packageName: 'org.smarttube.stable' }
      });
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        reducedMotion: true,
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, statusData);
          if (call.url === '/api/status?scope=lite') return makeJsonResponse(200, { ok: true, activeDisplayFps: 60, volume: { level: 11, max: 15, muted: false } });
          if (call.url === '/api/text') return makeJsonResponse(200, { ok: true, result: 'copied_only' });
          if (call.url === '/api/open_url') return makeJsonResponse(200, { ok: true, result: 'url_opened' });
          return makeJsonResponse(200, { ok: true, message: 'ok' });
        }
      });
      await h.flushMicrotasks();

      // V-24: #sleepSel synced to 30 min from sleepRemainingSec=1750 & sleepHdmiOff checked
      checkEq('V-24: sleepSel synced to 30 from active sleepRemainingSec', '30', h.$('sleepSel').value);
      checkEq('sleepHdmiOff checkbox synced to true', true, h.$('sleepHdmiOff').checked);
      check('live sleep countdown chip visible', !h.$('sleepCountdown').classList.contains('hidden'));
      check('3-pos Night Auto active', h.$('nightAutoBtn').classList.contains('active') && h.$('nightBtn').classList.contains('primary'));
      check('AFR 24 Hz button marked active via activeDisplayFps', h.$('afrRow').children[1].getAttribute('aria-pressed') === 'true');
      check('Now Playing bar visible with title & artist', !h.$('nowPlayingBar').classList.contains('hidden') && h.$('npTitle').textContent === 'Interstellar OST');
      checkEq('clockStyleSel synced to CINEMA', 'CINEMA', h.$('clockStyleSel').value);
      checkEq('wpLockChk synced to true', true, h.$('wpLockChk').checked);

      // Now Playing click launches player package
      h.fetchCalls.length = 0;
      await h.$('nowPlayingBtn').click();
      await h.flushMicrotasks();
      checkEq('Now Playing click launches packageName', JSON.stringify({ package: 'org.smarttube.stable' }), h.fetchCalls[0] && h.fetchCalls[0].body);

      // POST /api/open_url client allowlist: rejects bad schemes, accepts https://
      h.fetchCalls.length = 0;
      for (const badUrl of ['', 'javascript:alert(1)', 'file' + ':///etc/passwd', 'intent://foo', 'https://a.co/' + 'x'.repeat(2050)]) {
        h.$('urlIn').value = badUrl;
        await h.$('openUrlBtn').click();
      }
      checkEq('open_url rejects non-http(s)/oversized URLs locally (0 fetches)', 0, h.fetchCalls.length);
      h.$('urlIn').value = 'https://example.com/watch?v=1';
      await h.$('openUrlBtn').click();
      await h.flushMicrotasks();
      checkEq('open_url POST /api/open_url valid https', 'POST /api/open_url', `${h.fetchCalls[0].method} ${h.fetchCalls[0].url}`);
      checkEq('open_url payload url', JSON.stringify({ url: 'https://example.com/watch?v=1' }), h.fetchCalls[0].body);
      checkEq('open_url clears urlIn on success', '', h.$('urlIn').value);

      // Unrooted copied_only toast + 5 recent query chips
      for (const q of ['q1', 'q2', 'q3', 'q4', 'q5', 'q6']) {
        h.$('textInput').value = q;
        await h.$('sendTextBtn').click();
        await h.flushMicrotasks();
      }
      check('copied_only shows Скопировано в буфер ТВ', h.$('toast').textContent.includes('Скопировано в буфер ТВ'), h.$('toast').textContent);
      checkEq('recentSearchRow caps at 5 chips (newest first)', 5, h.$('recentSearchRow').children.length);
      checkEq('recentSearchRow newest chip is q6', 'q6', h.$('recentSearchRow').children[0].textContent);

      // Wallpaper 16:9 blob: preview created on change & revoked on upload
      const jpgMagic = padBytes([0xFF, 0xD8, 0xFF, 0xE0], 64);
      h.$('wpFile').files = [{ name: 'pic.jpg', size: 64, async arrayBuffer() { return jpgMagic; } }];
      h.$('wpFile').dispatchEvent({ type: 'change', target: h.$('wpFile') });
      await h.flushMicrotasks();
      check('wpFile change creates blob: preview URL & shows #wpPreview', !h.$('wpPreview').classList.contains('hidden') && h.$('wpPreview').src.startsWith('blob:'));
      const prevUrl = h.$('wpPreview').src;
      await h.$('wpUploadBtn').click();
      await h.flushMicrotasks();
      check('wpUpload revokes preview blob URL & hides #wpPreview', h.revokedUrls.includes(prevUrl) && h.$('wpPreview').classList.contains('hidden'));

      // HDMI sleep confirm modal + Пробудить toast action
      h.fetchCalls.length = 0;
      await h.$('hdmiSleepBtn').click();
      check('hdmiSleepBtn opens confirm modal (0 immediate fetches)', !h.$('modalBg').classList.contains('hidden') && h.fetchCalls.length === 0);
      await h.createdElements.filter(e => e.id === 'confirmOkBtn').pop().click();
      await h.flushMicrotasks();
      checkEq('hdmiSleep confirm sends hdmi_sleep', JSON.stringify({ action: 'hdmi_sleep' }), h.fetchCalls[0] && h.fetchCalls[0].body);
      check('hdmiSleep toast includes Пробудить action button', !!Array.from(h.$('toast').children).find(c => c.tagName === 'BUTTON' && c.textContent === 'Пробудить'));

      // prefers-reduced-motion disables navigator.vibrate
      await h.allElements.find(e => e.dataset.key === '19').click();
      await h.flushMicrotasks();
      checkEq('prefers-reduced-motion disables navigator.vibrate', 0, h.vibrateCalls.length);

      // Visibility-aware 25s ?scope=lite poll: fires when visible, 0 polls when hidden, immediate refresh on return!
      h.fetchCalls.length = 0;
      h.timers.fireAll(t => t.ms === 25000);
      await h.flushMicrotasks();
      checkEq('25s timer polls GET /api/status?scope=lite when visible', '/api/status?scope=lite', h.fetchCalls[0] && h.fetchCalls[0].url);
      checkEq('lite poll updates volume to 11/15 & AFR to 60 Hz', '11/15', h.$('volVal').textContent);
      check('lite poll updates AFR active to 60 Hz', h.$('afrRow').children[2].getAttribute('aria-pressed') === 'true');

      h.document.visibilityState = 'hidden';
      h.document.dispatchEvent({ type: 'visibilitychange' });
      h.fetchCalls.length = 0;
      h.timers.fireAll(t => t.ms === 25000);
      await h.flushMicrotasks();
      checkEq('hidden tab triggers 0 background poll requests', 0, h.fetchCalls.length);

      h.document.visibilityState = 'visible';
      h.document.dispatchEvent({ type: 'visibilitychange' });
      await h.flushMicrotasks();
      checkEq('returning to visible immediately triggers full /api/status (CONCURRENCY-018)', '/api/status', h.fetchCalls[0] && h.fetchCalls[0].url);
      checkEq('entire Suite 9 used 0 window.confirm() calls', 0, h.confirmCalls.length);
    }

    // 9e-1. QA P1 #1: applyLiteState merges root & partial telemetry, preserves sleep/night AUTO & user-opened <details>
    {
      let litePayload = { ok: true, bridgeAvailable: false, socTempC: 64.5, wifiRssi: -52, ram: { availMb: 1200, totalMb: 2048 }, nightActive: false, sleepHdmiOff: false };
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') {
            return makeJsonResponse(200, sampleValidStatus({
              bridgeAvailable: false, nightMode: 'AUTO', nightActive: true,
              sleepActive: true, sleepRemainingSec: 1800, sleepHdmiOff: true
            }));
          }
          if (call.url === '/api/status?scope=lite') return makeJsonResponse(200, litePayload);
          return makeJsonResponse(200, { ok: true });
        }
      });
      await h.flushMicrotasks();
      checkEq('unrooted initial load collapses dpadDetails', false, h.$('dpadDetails').open);
      h.$('dpadDetails').open = true;
      const telDetBefore = Array.from(h.$('telHw').children).find(c => c.tagName === 'DETAILS');
      if (telDetBefore) telDetBefore.open = true;

      h.timers.fireAll(t => t.ms === 25000);
      await h.flushMicrotasks();
      checkEq('lite poll does NOT collapse user-expanded dpadDetails', true, h.$('dpadDetails').open);
      check('lite poll merges root socTempC/wifiRssi/ram while keeping SSID/IP/Disk/CPU',
        h.$('telNet').textContent.includes('Home5G') && h.$('telNet').textContent.includes('-52 dBm') &&
        h.$('telHw').textContent.includes('SoC 64.5°C') && h.$('telHw').textContent.includes('RAM 1.17/2.00 ГБ') &&
        h.$('telHw').textContent.includes('Диск ') && h.$('telHw').textContent.includes('CPU '),
        h.$('telNet').textContent + ' | ' + h.$('telHw').textContent);
      const telDetAfter = Array.from(h.$('telHw').children).find(c => c.tagName === 'DETAILS');
      checkEq('lite poll preserves expanded tel-more details', true, !!(telDetAfter && telDetAfter.open));
      checkEq('partial lite nightActive without nightMode preserves AUTO', true, h.$('nightAutoBtn').classList.contains('active'));
      checkEq('partial lite sleepHdmiOff:false updates checkbox without clearing active sleep timer', false, h.$('sleepHdmiOff').checked);
      check('partial lite sleepHdmiOff:false preserves sleepSel=30 and countdown',
        h.$('sleepSel').value === '30' && !h.$('sleepCountdown').classList.contains('hidden'));

      litePayload = { ok: true, bridgeAvailable: false, telemetry: { socTempC: 71.2 } };
      h.timers.fireAll(t => t.ms === 25000);
      await h.flushMicrotasks();
      check('partial s.telemetry merges socTempC=71.2 without wiping SSID/Disk',
        h.$('telNet').textContent.includes('Home5G') && h.$('telHw').textContent.includes('SoC 71.2°C') && h.$('telHw').textContent.includes('Диск '));
    }

    // 9e-2. QA P1 #2 + P3: ARIA 1.2 roles, aria-hidden icon spans preserved on updates, dead CSS/ERR_MAP removed
    {
      checkEq('ARIA 1.2: #touchpad uses role="application"', 'application', createHarness(html, scriptSrc).$('touchpad').getAttribute('role'));
      checkEq('ARIA 1.2: #recentSearchRow uses role="group"', 'group', createHarness(html, scriptSrc).$('recentSearchRow').getAttribute('role'));
      check('dead .grid3 CSS removed', !html.includes('.grid3'));
      check('dead ERR_MAP.payload_too_large removed', !scriptSrc.includes('payload_too_large:'));
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ nightActive: true }));
          return makeJsonResponse(200, { ok: true, result: 'volume_muted' });
        }
      });
      await h.flushMicrotasks();
      await h.$('kbdToggle').click();
      await h.$('toggleDockEdit').click();
      await h.$('muteBtn').click();
      await h.flushMicrotasks();
      for (const id of ['nightBtn', 'kbdToggle', 'toggleDockEdit', 'muteBtn']) {
        const sp = h.$(id).children[0];
        check(`setIconBtn keeps aria-hidden span on #${id}`, !!(sp && sp.tagName === 'SPAN' && sp.getAttribute('aria-hidden') === 'true'));
      }
    }

    // 9e-3. QA P2 #3: attachHoldRepeat stops cleanly on el.blur, window.blur, hidden tab & second-button press (even mid-await)
    {
      let resolvePending = null;
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
          if (resolvePending === 'HOLD') {
            return await new Promise(res => { resolvePending = () => res(makeJsonResponse(200, { ok: true })); });
          }
          return makeJsonResponse(200, { ok: true });
        }
      });
      await h.flushMicrotasks();
      const upBtn = h.allElements.find(e => e.dataset.key === '19');
      const dnBtn = h.allElements.find(e => e.dataset.key === '20');

      // Stop on el.blur before 420ms repeat fires
      h.fetchCalls.length = 0;
      upBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
      upBtn.dispatchEvent({ type: 'blur' });
      h.timers.fireAll(t => t.ms === 420 || t.ms === 170);
      await h.flushMicrotasks();
      checkEq('hold-repeat stops on el.blur (0 fetches)', 0, h.fetchCalls.length);

      // Stop mid-await on window.blur: resolving in-flight fetch must NOT schedule 170ms repeat
      h.fetchCalls.length = 0;
      resolvePending = 'HOLD';
      upBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
      h.timers.fireAll(t => t.ms === 420);
      await h.flushMicrotasks();
      checkEq('hold-repeat fired initial repeat fetch', 1, h.fetchCalls.length);
      h.window.dispatchEvent({ type: 'blur' });
      if (typeof resolvePending === 'function') resolvePending();
      resolvePending = null;
      await h.flushMicrotasks();
      h.timers.fireAll(t => t.ms === 170);
      await h.flushMicrotasks();
      checkEq('window.blur mid-await prevents 170ms reschedule', 1, h.fetchCalls.length);

      // Starting hold on button B cancels button A even mid-await
      h.fetchCalls.length = 0;
      resolvePending = 'HOLD';
      upBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
      h.timers.fireAll(t => t.ms === 420);
      await h.flushMicrotasks();
      dnBtn.dispatchEvent({ type: 'pointerdown', button: 0 });
      if (typeof resolvePending === 'function') resolvePending();
      resolvePending = null;
      await h.flushMicrotasks();
      checkEq('button B cancels button A hold without scheduling A 170ms timer', 0, h.timers.list().filter(t => t.ms === 170).length);
      h.document.visibilityState = 'hidden';
      h.document.dispatchEvent({ type: 'visibilitychange' });
      checkEq('visibilitychange hidden clears button B 420ms hold timer', 0, h.timers.list().filter(t => t.ms === 420).length);
    }

    // 9e-4. QA P2 #4: visibilitychange hidden stops rebootPollTimer & refreshTimer; visible resumes reboot watch & pending refresh
    {
      let liteCount = 0;
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
          if (call.url === '/api/status?scope=lite') { liteCount++; return makeJsonResponse(503, { ok: false, error: 'service_unavailable' }); }
          return makeJsonResponse(200, { ok: true, message: 'reboot_sent' });
        }
      });
      await h.flushMicrotasks();
      await h.$('rebootBtn').click();
      await h.createdElements.filter(e => e.id === 'rebootConfirmBtn').pop().click();
      await h.flushMicrotasks();
      // Also queue a refreshTimer via night_toggle (no state returned -> scheduleStatusRefresh(350))
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      check('rebootPollTimer (5000ms) and refreshTimer (350ms) scheduled', h.timers.list().some(t => t.ms === 5000) && h.timers.list().some(t => t.ms === 350));

      h.document.visibilityState = 'hidden';
      h.document.dispatchEvent({ type: 'visibilitychange' });
      checkEq('hidden clears rebootPollTimer, refreshTimer, pollTimer', 0, h.timers.list().filter(t => t.ms === 5000 || t.ms === 3000 || t.ms === 350 || t.ms === 25000).length);

      h.fetchCalls.length = 0;
      h.document.visibilityState = 'visible';
      h.document.dispatchEvent({ type: 'visibilitychange' });
      await h.flushMicrotasks();
      check('returning to visible flushes pendingFullRefresh via /api/status', h.fetchCalls.some(c => c.url === '/api/status'));
      check('returning to visible reschedules reboot watch (1000ms)', h.timers.list().some(t => t.ms === 1000));
      h.timers.fireAll(t => t.ms === 1000);
      await h.flushMicrotasks();
      check('resumed reboot watch pings /api/status?scope=lite', liteCount >= 1);
    }

    // 9e-5. QA P2 #5: Explicit returnFocusEl restores focus to #shotBtn & #importBtn even when activeElement reset to body
    {
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
          if (call.url === '/api/screenshot') {
            return { ok: true, status: 200, async blob() { return new Blob([new Uint8Array([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])], { type: 'image/png' }); } };
          }
          return makeJsonResponse(200, { ok: true });
        }
      });
      await h.flushMicrotasks();

      // Simulate real browser: disabling #shotBtn during withBusy resets document.activeElement to document.body
      h.document.activeElement = h.document.body;
      await h.$('shotBtn').click();
      await h.flushMicrotasks();
      check('screenshot modal opened', !h.$('modalBg').classList.contains('hidden'));
      await h.createdElements.filter(e => e.id === 'modalCloseBtn').pop().click();
      checkEq('closing screenshot modal returns focus to #shotBtn despite body activeElement', 'shotBtn', h.document.activeElement && h.document.activeElement.id);

      // Same for #importBtn -> #backupFile change confirm modal
      h.document.activeElement = h.document.body;
      const validBk = JSON.stringify({ schemaVersion: 3, appearance: { homeMode: 'DOCK' } });
      h.$('backupFile').files = [{ name: 'b.json', size: validBk.length, async text() { return validBk; } }];
      h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
      await h.flushMicrotasks();
      await h.createdElements.filter(e => e.id === 'backupCancelBtn').pop().click();
      checkEq('canceling backup modal returns focus to #importBtn despite body activeElement', 'importBtn', h.document.activeElement && h.document.activeElement.id);
    }

    // 9e-6. QA P2 #6/#7 + P3: wpUpload error clears input/src, empty night hours rejected, strict open_url, Enter err, isRawCode, resetToLogin
    {
      let keyFail = false;
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
          if (call.url === '/api/wallpaper') return makeJsonResponse(500, { ok: false, error: 'storage_write_failed' });
          if (call.url === '/api/key' && keyFail) return makeJsonResponse(500, { ok: false, error: '_internal_proto_err' });
          if (call.url === '/api/action') return makeJsonResponse(500, { ok: false, error: 'hasOwnProperty' });
          return makeJsonResponse(200, { ok: true, result: 'ok' });
        }
      });
      await h.flushMicrotasks();

      // QA P2 #6: wpUpload server error clears #wpFile.value, revokes blob URL, removes src attr
      const jpgMagic = padBytes([0xFF, 0xD8, 0xFF, 0xE0], 64);
      h.$('wpFile').value = 'C:\\fakepath\\bad.jpg';
      h.$('wpFile').files = [{ name: 'bad.jpg', size: 64, async arrayBuffer() { return jpgMagic; } }];
      h.$('wpFile').dispatchEvent({ type: 'change', target: h.$('wpFile') });
      await h.flushMicrotasks();
      const badPrevUrl = h.$('wpPreview').src;
      await h.$('wpUploadBtn').click();
      await h.flushMicrotasks();
      checkEq('wpUpload 500 clears #wpFile.value', '', h.$('wpFile').value);
      check('wpUpload 500 revokes blob URL, hides preview & removes src attr',
        h.revokedUrls.includes(badPrevUrl) && h.$('wpPreview').classList.contains('hidden') && h.$('wpPreview').getAttribute('src') === null);

      // QA P2 #7: saveNightHoursBtn rejects empty / whitespace / non-integer inputs (0 fetches)
      h.fetchCalls.length = 0;
      h.$('nightStartIn').value = '';
      h.$('nightEndIn').value = '';
      await h.$('saveNightHoursBtn').click();
      h.$('nightStartIn').value = '   ';
      h.$('nightEndIn').value = '7';
      await h.$('saveNightHoursBtn').click();
      checkEq('empty night hours inputs rejected locally (0 fetches)', 0, h.fetchCalls.length);
      check('empty night hours shows invalid_night_hours error', h.$('toast').textContent.includes('0–23'), h.$('toast').textContent);

      // P3: strict open_url rejects control chars, @ userinfo, dot-only host, invalid port
      h.fetchCalls.length = 0;
      for (const bad of ['http://example.com/\u0000x', 'https://user' + '@evil.com/a', 'http://' + '@evil.com', 'http://../a', 'http://example.com:99999/a']) {
        h.$('urlIn').value = bad;
        await h.$('openUrlBtn').click();
      }
      checkEq('strict open_url rejects control chars, @ userinfo, .. host, bad port (0 fetches)', 0, h.fetchCalls.length);

      // P3: pasteEnterBtn surfaces Enter key error instead of fake success + isRawCode filters _leading & hasOwnProperty
      keyFail = true;
      h.$('textInput').value = 'hello tv';
      await h.$('pasteEnterBtn').click();
      await h.flushMicrotasks();
      check('pasteEnterBtn surfaces Enter failure toast and hides raw _internal_proto_err',
        h.$('toast').classList.contains('is-err') && !h.$('toast').textContent.includes('_internal_proto_err'), h.$('toast').textContent);
      await h.$('nightBtn').click();
      await h.flushMicrotasks();
      check('isRawCode filters hasOwnProperty', !h.$('toast').textContent.includes('hasOwnProperty'), h.$('toast').textContent);

      // P3: logout / resetToLogin clears #rememberPin, #wolNameIn, #nightStartIn, #nightEndIn
      h.$('rememberPin').checked = true;
      h.$('wolNameIn').value = 'GamingPC';
      h.$('nightStartIn').value = '22';
      h.$('nightEndIn').value = '7';
      await h.$('logoutBtn').click();
      checkEq('logout unchecks #rememberPin', false, h.$('rememberPin').checked);
      checkEq('logout clears #wolNameIn', '', h.$('wolNameIn').value);
      checkEq('logout clears #nightStartIn & #nightEndIn', ':', `${h.$('nightStartIn').value}:${h.$('nightEndIn').value}`);
    }
  }

  // === 10. Wave 5 Polish & Regressions (sleepHdmiOff, withBusy focus, HTTP LAN copy, ARIA, preview, P3) ===
  {
    // 10a. Unrooted #sleepHdmiOff disabled + honest label + dynamic #kbdHint + #kbdToggle outside collapsed #dpadDetails
    {
      let bridgeOn = false;
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: bridgeOn, wolName: 'Игровой ПК' }));
          return makeJsonResponse(200, { ok: true });
        }
      });
      await h.flushMicrotasks();
      checkEq('W5 unrooted disables #sleepHdmiOff', true, h.$('sleepHdmiOff').disabled);
      checkEq('[BUG-134] W5 unrooted #sleepHdmiOffLbl clarifies root-мост', 'Выключать HDMI-CEC по таймеру (нужен root-мост)', h.$('sleepHdmiOffLbl').textContent);
      checkEq('W5 unrooted #kbdHint only lists unrooted hotkeys', 'Клавиатура ПК: Пробел, +/-, M', h.$('kbdHint').textContent);
      check('W5 #kbdToggle is in #mediaCard (not inside collapsed #dpadDetails)', html.indexOf('id="kbdToggle"') > html.indexOf('id="mediaCard"'));
      check('W5 #wolBtn synced with wolName', h.$('wolBtn').textContent.includes('Игровой ПК'), h.$('wolBtn').textContent);

      bridgeOn = true;
      await h.$('refreshBtn').click();
      await h.flushMicrotasks();
      checkEq('W5 rooted re-enables #sleepHdmiOff', false, h.$('sleepHdmiOff').disabled);
      checkEq('W5 rooted restores #sleepHdmiOffLbl', 'Выключать HDMI-CEC по таймеру', h.$('sleepHdmiOffLbl').textContent);
      check('W5 rooted restores full #kbdHint', h.$('kbdHint').textContent.includes('стрелки'));
    }

    // 10b. withBusy focus restore + confirm modal detached returnFocusEl fallback + dynamic aria-labelledby
    {
      let releaseReq = null;
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ bridgeAvailable: true }));
          if (call.url === '/api/dock') return makeJsonResponse(200, { ok: true, changed: true, message: 'dock_updated' });
          if (releaseReq === 'HOLD') return await new Promise(res => { releaseReq = () => res(makeJsonResponse(200, { ok: true, result: 'night_updated' })); });
          return makeJsonResponse(200, { ok: true });
        }
      });
      await h.flushMicrotasks();

      // Dynamic aria-labelledby absent initially, present when open, removed on close
      checkEq('W5 #modalBg has no dangling aria-labelledby when closed', null, h.$('modalBg').getAttribute('aria-labelledby'));
      await h.$('rebootBtn').click();
      checkEq('W5 openModal sets aria-labelledby=modalTitle', 'modalTitle', h.$('modalBg').getAttribute('aria-labelledby'));
      await h.createdElements.filter(e => e.id === 'rebootCancelBtn').pop().click();
      checkEq('W5 closeModal removes aria-labelledby', null, h.$('modalBg').getAttribute('aria-labelledby'));

      // withBusy focus restore when browser blurs disabled button to document.body
      const nBtn = h.$('nightBtn');
      nBtn.focus();
      releaseReq = 'HOLD';
      const p1 = nBtn.click();
      await h.flushMicrotasks();
      checkEq('W5 withBusy disables focused button', true, nBtn.disabled);
      h.document.activeElement = h.document.body; // Simulate real browser blur on disable
      releaseReq();
      await p1;
      await h.flushMicrotasks();
      check('W5 withBusy restores focus to button after re-enable', h.document.activeElement === nBtn, h.document.activeElement && h.document.activeElement.id);

      // withBusy does NOT steal focus if user moved focus to another input while in-flight
      nBtn.focus();
      releaseReq = 'HOLD';
      const p2 = nBtn.click();
      await h.flushMicrotasks();
      h.$('appSearch').focus();
      releaseReq();
      await p2;
      await h.flushMicrotasks();
      check('W5 withBusy does not steal focus moved elsewhere', h.document.activeElement === h.$('appSearch'), h.document.activeElement && h.document.activeElement.id);

      // Detached returnFocusEl in openConfirmModal (Dock reset button destroyed by re-render) falls back to #toggleDockEdit, NOT body
      await h.$('toggleDockEdit').click();
      const resetBtn = Array.from(h.$('dockEditor').children).slice(-1)[0].children[0];
      await resetBtn.click();
      await h.createdElements.filter(e => e.id === 'confirmOkBtn').pop().click();
      await h.flushMicrotasks();
      check('W5 detached confirm opener focuses fallback #toggleDockEdit (not body)', h.document.activeElement === h.$('toggleDockEdit'), h.document.activeElement && h.document.activeElement.id);
    }

    // 10c. HTTP LAN execCommand('copy') fallback, failure error toast, double-click origLabel & location.origin substitution
    {
      let execResult = true;
      let copiedValue = '';
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        clipboard: undefined,
        location: { origin: 'http://192.168.0.50:8765', port: '8765' },
        execCommand(cmd) {
          if (cmd !== 'copy') return false;
          const ta = Array.from(h.document.body.children).find(c => c.tagName === 'TEXTAREA');
          if (ta) copiedValue = ta.value;
          return execResult;
        },
        fetchHandler: async () => makeJsonResponse(200, sampleValidStatus())
      });
      await h.flushMicrotasks();
      check('W5 snippet origin replaced http://<TV-IP>:8765 with location.origin & kept <PIN>',
        h.$('snipCurl').textContent.includes('http://192.168.0.50:8765/api/action') &&
        h.$('snipCurl').textContent.includes('<PIN>') && !h.$('snipCurl').textContent.includes('739104'));

      const copyBtn = h.allElements.find(e => e.dataset.snip === 'curl');
      await copyBtn.click();
      await h.flushMicrotasks();
      check('W5 execCommand fallback copied snippet via temp textarea and cleaned up', copiedValue.includes('192.168.0.50:8765') && !Array.from(h.document.body.children).some(c => c.tagName === 'TEXTAREA'));
      checkEq('W5 copy success shows ✓ Скопировано', '✓ Скопировано', copyBtn.textContent);
      // Double-click before 1500ms MUST preserve original label via dataset.origLabel
      await copyBtn.click();
      await h.flushMicrotasks();
      h.timers.fireAll(t => t.ms === 1500);
      checkEq('W5 double-click copy restores Копировать (not stuck)', 'Копировать', copyBtn.textContent);

      // Copy failure returns honest err toast and never falsely says ✓ Скопировано
      execResult = false;
      await copyBtn.click();
      await h.flushMicrotasks();
      check('W5 failed copy shows err toast & keeps Копировать', h.$('toast').classList.contains('is-err') && copyBtn.textContent === 'Копировать');
    }

    // 10d. weather_network_error, backup preview webRemote/bootAutoLaunch/sleep warnings, P3 rollbacks & CSS/labels
    {
      let nextCfgResp = makeJsonResponse(503, { ok: false, error: 'weather_network_error' });
      let nextWakeResp = makeJsonResponse(503, { ok: false, error: 'bridge_busy' });
      const h = createHarness(html, scriptSrc, {
        initialSessionStorage: { ambient_home_pin_v3: '739104' },
        location: { origin: 'http://192.168.0.50:8765', port: '8765' },
        fetchHandler: async (call) => {
          if (call.url === '/api/status') return makeJsonResponse(200, sampleValidStatus({ wallpaperSource: 'ALL', clockStyle: 'CINEMA' }));
          if (call.url === '/api/config') return nextCfgResp;
          if (call.url === '/api/action' && JSON.parse(call.body).action === 'hdmi_wake') return nextWakeResp;
          return makeJsonResponse(200, { ok: true, message: 'sleep_sent' });
        }
      });
      await h.flushMicrotasks();

      // weather_network_error 503 localized toast
      h.$('cityIn').value = 'Томск';
      await h.$('saveCityBtn').click();
      await h.flushMicrotasks();
      check('W5 weather_network_error shows Russian network error (not city_not_found)',
        h.$('toast').classList.contains('is-err') && h.$('toast').textContent.includes('сервера погоды'), h.$('toast').textContent);

      // P3 select rollback on API error
      h.$('wpSourceSel').value = 'GRADIENT';
      h.$('wpSourceSel').dispatchEvent({ type: 'change', target: h.$('wpSourceSel') });
      await h.flushMicrotasks();
      checkEq('W5 wpSourceSel rolls back to ALL on error', 'ALL', h.$('wpSourceSel').value);

      h.$('clockStyleSel').value = 'ANALOG';
      h.$('clockStyleSel').dispatchEvent({ type: 'change', target: h.$('clockStyleSel') });
      await h.flushMicrotasks();
      checkEq('W5 clockStyleSel rolls back to CINEMA on error', 'CINEMA', h.$('clockStyleSel').value);

      // P3 bindEnter on nightStartIn / nightEndIn
      nextCfgResp = makeJsonResponse(200, { ok: true, message: 'config_saved' });
      h.fetchCalls.length = 0;
      h.$('nightStartIn').value = '22';
      h.$('nightEndIn').value = '7';
      h.$('nightEndIn').dispatchEvent({ type: 'keydown', key: 'Enter', preventDefault() {} });
      await h.flushMicrotasks();
      checkEq('W5 nightEndIn Enter submits /api/config', '/api/config', h.fetchCalls[0] && h.fetchCalls[0].url);

      // P3 hdmiSleep toast Пробудить shows error toast when wake fails
      await h.$('hdmiSleepBtn').click();
      await h.createdElements.filter(e => e.id === 'confirmOkBtn').pop().click();
      await h.flushMicrotasks();
      const wakeActionBtn = Array.from(h.$('toast').children).find(c => c.tagName === 'BUTTON' && c.textContent === 'Пробудить');
      await wakeActionBtn.click();
      await h.flushMicrotasks();
      check('W5 failed Пробудить toast action surfaces err toast', h.$('toast').classList.contains('is-err') && h.$('toast').textContent.includes('Root-мост занят'), h.$('toast').textContent);

      // Backup preview lists sleep/bootAutoLaunch/webRemote + warns on disabled webRemote & port change
      const bkDis = JSON.stringify({ schemaVersion: 3, sleep: { hdmiOff: true }, bootAutoLaunch: { enabled: false }, webRemote: { enabled: false, port: 8765 } });
      h.$('backupFile').files = [{ name: 'dis.json', size: bkDis.length, async text() { return bkDis; } }];
      h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
      await h.flushMicrotasks();
      const disTxt = h.$('modalBody').textContent;
      check('W5 backup preview lists localized Russian sections & warns on enabled:false',
        disTxt.includes('Таймер сна') && disTxt.includes('Автозапуск') && disTxt.includes('LAN Web-пульт') && disTxt.includes('отключит Web-пульт'), disTxt);
      await h.createdElements.filter(e => e.id === 'backupCancelBtn').pop().click();

      const bkPort = JSON.stringify({ schemaVersion: 3, webRemote: { enabled: true, port: 9090 } });
      h.$('backupFile').files = [{ name: 'port.json', size: bkPort.length, async text() { return bkPort; } }];
      h.$('backupFile').dispatchEvent({ type: 'change', target: h.$('backupFile') });
      await h.flushMicrotasks();
      check('W5 backup preview warns on webRemote port change :9090', h.$('modalBody').textContent.includes(':9090'), h.$('modalBody').textContent);
      await h.createdElements.filter(e => e.id === 'backupCancelBtn').pop().click();

      // CSS & accessible labels assertions
      const styleMatch = html.match(/<style>([\s\S]*?)<\/style>/);
      const cssSrc = styleMatch ? styleMatch[1] : '';
      const baseFlexIdx = cssSrc.indexOf('#textInput,#wpFile{flex:1}');
      const media480Idx = cssSrc.indexOf('@media (max-width:480px){#textInput,#wpFile{flex:1 0 100%}');
      check('W5 CSS places #textInput,#wpFile{flex:1} before @media (max-width:480px) stacking', baseFlexIdx >= 0 && media480Idx > baseFlexIdx);
      const textInputTag = (html.match(/<input[^>]*\bid="textInput"[^>]*>/) || [''])[0];
      const wpFileTag = (html.match(/<input[^>]*\bid="wpFile"[^>]*>/) || [''])[0];
      check('W5 #textInput has no inline style="flex:..." overriding @media (max-width:480px)', !/\bstyle=/.test(textInputTag), textInputTag);
      check('W5 #wpFile has no inline style="flex:..." overriding @media (max-width:480px)', !/\bstyle=/.test(wpFileTag), wpFileTag);
      check('W5 CSS .apps uses auto-fit minmax(min(100%,15rem),1fr) for 200% zoom', cssSrc.includes('repeat(auto-fit,minmax(min(100%,15rem),1fr))'));
      const mixedVendorRules = cssSrc.match(/[^{}]*::-webkit-[^{},]*,[^{}]*::-moz-[^{}]*\{|[^{}]*::-moz-[^{},]*,[^{}]*::-webkit-[^{}]*\{/g) || [];
      checkEq('W5 CSS has 0 comma-grouped ::-webkit- and ::-moz- selector lists', 0, mixedVendorRules.length);
      for (const sel of [
        '.mini-bar::-webkit-progress-value{',
        '.mini-bar::-moz-progress-bar{',
        '#volSlider::-webkit-slider-runnable-track{',
        '#volSlider::-moz-range-track{',
        '#volSlider::-webkit-slider-thumb{',
        '#volSlider::-moz-range-thumb{'
      ]) {
        check(`W5 CSS forced-colors defines standalone rule ${sel}`, cssSrc.includes(sel));
      }
      for (const targetId of ['cityIn', 'macIn', 'wolNameIn', 'nightStartIn']) {
        check(`W5 settingsCard has visible <label for="${targetId}">`, html.includes(`for="${targetId}"`));
      }
    }
  }

}
