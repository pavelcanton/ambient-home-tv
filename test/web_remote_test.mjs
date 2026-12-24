#!/usr/bin/env node
/**
 * Independent hard Node VM + faithful DOM + Fetch security & protocol test suite
 * for launcher/res/raw/web_remote.html (zero external npm dependencies).
 *
 * Modularized under launcher/test/web_remote/ (ARCH-007):
 * - web_remote_harness.mjs: non-Array HTMLCollection, real URL subclass, tree connectivity, timers
 * - suite_security_auth_controls.mjs: hygiene, XSS traps, auth lifecycle, controls, races, ERR_MAP/OK_MAP
 * - suite_features_v32.mjs: health card, volume/media, touchpad/kbd, dock, backup, screenshot, reboot, WCAG
 * - suite_wave42c_specs.mjs: 4.2-C1 PWA fixes, offline banner, backup rollback, wallpaper manager
 * - suite_wave42c2_a11y_qw.mjs: 4.2-C2 PWA A11y, UX & Quick Wins (UX-006..011, UX-018..021, PROTO-006, QW-*)
 */

import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { createTracker, FakeElement, loadWebRemoteHtml, TEST_ROOT_DIR } from './web_remote/web_remote_harness.mjs';
import { runSecurityAuthControlsSuite } from './web_remote/suite_security_auth_controls.mjs';
import { runFeaturesV32Suite } from './web_remote/suite_features_v32.mjs';
import { runWave42cSpecsSuite, runWave42c1OnlyCase } from './web_remote/suite_wave42c_specs.mjs';
import { runWave42c2A11yQwSuite, runWave42c2OnlyCase } from './web_remote/suite_wave42c2_a11y_qw.mjs';
import { runCc741dSuite, runCc741dOnlyCase } from './web_remote/suite_cc7_41d.mjs';

// Enable standard W3C DOM click bubbling on FakeElement so event delegation works faithfully in Node VM tests
if (!FakeElement.prototype._cc7BubblePatched) {
  const origClick = FakeElement.prototype.click;
  FakeElement.prototype.click = async function clickWithBubble() {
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
  };
  FakeElement.prototype._cc7BubblePatched = true;
  void origClick;
}

function parseArgValue(argv, prefix) {
  for (const arg of argv) {
    if (arg.startsWith(prefix)) return arg.slice(prefix.length).trim();
  }
  return '';
}

async function runAllTests() {
  const tracker = createTracker();
  const check = tracker.check.bind(tracker);
  const checkEq = tracker.checkEq.bind(tracker);
  const { rawBytes, html, scripts } = loadWebRemoteHtml();
  const argv = process.argv.slice(2);
  const cc7Filter = parseArgValue(argv, '--cc7=') || String(process.env.CC7_FILTER || '').trim();
  const onlyId = parseArgValue(argv, '--only=');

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

  const { passed, failed } = tracker.summary();
  console.log(`web_remote_test.mjs: passed=${passed} failed=${failed}`);
  if (failed > 0) process.exit(1);
}

runAllTests().catch(err => {
  console.error('FATAL in web_remote_test.mjs:', err);
  process.exit(1);
});
