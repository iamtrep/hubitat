#!/usr/bin/env node
// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit test for the Zigbee "sent by hub" count in the SPA's radio stats.
//
// The hub ships radioStats.zigbeeHubSent apart from the per-device Zigbee counts. Checkpoints
// saved before that split hold the hub entry ("This hub", no id) in radioStats.zigbee;
// normRadioStats moves it out, and zeroBaseline/diffStats carry the count through a comparison.
// This EXTRACTS the shipped functions from hub_inspector_ui.html by name (brace-matched).
//
// Run: node apps/HubInspector/tests/test-zigbee-hub-sent.js
'use strict';
const fs = require('fs');
const os = require('os');
const path = require('path');
const assert = require('assert');

const src = fs.readFileSync(path.join(__dirname, '..', 'hub_inspector_ui.html'), 'utf8');

function extractFn(name) {
  const start = src.indexOf('function ' + name + '(');
  assert(start >= 0, 'function not found in HTML: ' + name);
  let depth = 0, i = src.indexOf('{', start);
  for (; i < src.length; i++) {
    if (src[i] === '{') depth++;
    else if (src[i] === '}') { depth--; if (depth === 0) { i++; break; } }
  }
  return src.slice(start, i);
}

const names = ['parseRuntimeMs', 'fmsDuration', 'normRadioStats', 'flattenRadioDevices', 'zeroBaseline', 'diffStats'];
const tmp = path.join(os.tmpdir(), 'hd_hubsent_' + process.pid + '.js');
fs.writeFileSync(tmp, names.map(extractFn).join('\n') + '\nmodule.exports = { ' + names.join(', ') + ' };');
const { normRadioStats, flattenRadioDevices, zeroBaseline, diffStats } = require(tmp);
process.on('exit', () => { try { fs.unlinkSync(tmp); } catch (e) {} });

let pass = 0, fail = 0;
function t(name, fn){ try { fn(); pass++; console.log('  ok   ' + name); }
  catch (e) { fail++; console.log('  FAIL ' + name + '\n         ' + e.message); } }

const dev = (id, n) => ({ id, name: 'D' + id, msgCount: n });
const oldCp = (ts, hub, a) => ({ timestampMs: ts, radioStats: { zwave: [],
  zigbee: [{ id: null, name: 'This hub', msgCount: hub }, dev(50, a)] } });
const newCp = (ts, hub, a) => ({ timestampMs: ts, radioStats: { zwave: [], zigbee: [dev(50, a)], zigbeeHubSent: hub } });

t('old checkpoint: hub entry moves out of the device list', () => {
  const r = normRadioStats(oldCp(0, 400, 300).radioStats);
  assert.deepStrictEqual(r.zigbee.map(d => d.id), [50]);
  assert.strictEqual(r.zigbeeHubSent, 400);
  assert.deepStrictEqual(flattenRadioDevices(r).map(d => d.deviceId), [50]);
});

t('new or pre-hub-entry stats pass through unchanged', () => {
  const a = newCp(0, 400, 300).radioStats;
  assert.strictEqual(normRadioStats(a), a);
  const b = { zwave: [], zigbee: [dev(50, 1)] };
  assert.strictEqual(normRadioStats(b), b);
  assert.strictEqual(normRadioStats(null), null);
});

t('interval: old baseline vs new checkpoint', () => {
  const r = diffStats(oldCp(60000, 400, 300), newCp(660000, 432, 332)).radioStats;
  assert.strictEqual(r.zigbeeHubSent, 32);
  assert.deepStrictEqual(r.zigbee.map(d => [d.id, d.msgCount]), [[50, 32]]);
});

t('interval: two old checkpoints', () => {
  const r = diffStats(oldCp(60000, 400, 300), oldCp(660000, 432, 332)).radioStats;
  assert.strictEqual(r.zigbeeHubSent, 32);
  assert.deepStrictEqual(r.zigbee.map(d => d.id), [50]);
});

t('interval: restart between points gives no value', () => {
  assert.strictEqual(diffStats(newCp(60000, 400, 300), newCp(660000, 10, 5)).radioStats.zigbeeHubSent, null);
});

t('interval: baseline without a hub count gives no value', () => {
  const base = { timestampMs: 60000, radioStats: { zwave: [], zigbee: [dev(50, 300)] } };
  assert.strictEqual(diffStats(base, newCp(660000, 432, 332)).radioStats.zigbeeHubSent, null);
});

t('startup baseline: hub count since boot', () => {
  const comp = { ...oldCp(660000, 432, 332), uptimeSeconds: 600 };
  const r = diffStats(zeroBaseline(comp), comp).radioStats;
  assert.strictEqual(r.zigbeeHubSent, 432);
  assert.deepStrictEqual(r.zigbee.map(d => d.id), [50]);
});

console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
