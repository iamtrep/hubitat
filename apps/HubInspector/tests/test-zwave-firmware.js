#!/usr/bin/env node
// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit test for the Network tab's Z-Wave device firmware check: zwFwRows() turns the hub's
// /hub/zwave/deviceFirmware/available answers into one row per node, and zwFwCmp() orders
// versions, and zwFwSupported() decides whether the button shows. EXTRACTED from hub_inspector_ui.html by name. The answer shape is the one a
// Z-Wave JS hub returned; versions and changelogs are invented.
//
// Run: node apps/HubInspector/tests/test-zwave-firmware.js
'use strict';
const fs = require('fs'), os = require('os'), path = require('path'), assert = require('assert');
const src = fs.readFileSync(path.join(__dirname, '..', 'hub_inspector_ui.html'), 'utf8');

function extractFn(name) {
  const start = src.indexOf('function ' + name + '(');
  assert(start >= 0, 'function not found: ' + name);
  const open = src.indexOf('{', start);
  let depth = 0, i = open;
  for (; i < src.length; i++) {
    if (src[i] === '{') depth++;
    else if (src[i] === '}') { depth--; if (depth === 0) { i++; break; } }
  }
  return src.slice(start, i);
}
const tmp = path.join(os.tmpdir(), 'hd_zwfw_' + process.pid + '.js');
const minFw = (src.match(/const ZW_FW_DISCOVERY_MIN_FW='([^']+)'/) || [])[1];
assert(minFw, 'ZW_FW_DISCOVERY_MIN_FW not found');
fs.writeFileSync(tmp, "const ZW_FW_DISCOVERY_MIN_FW='" + minFw + "';\n" + ['zwFwRows', 'zwFwCmp', 'zwFwSupported'].map(extractFn).join('\n') + '\nmodule.exports={zwFwRows,zwFwCmp,zwFwSupported,minFw:ZW_FW_DISCOVERY_MIN_FW};');
const { zwFwRows, zwFwCmp, zwFwSupported, minFw: MIN } = require(tmp);
process.on('exit', () => { try { fs.unlinkSync(tmp); } catch (e) {} });

let pass = 0, fail = 0;
function t(n, fn) { try { fn(); pass++; console.log('  ok   ' + n); }
  catch (e) { fail++; console.log('  FAIL ' + n + '\n         ' + e.message); } }

const up = (version, downgrade, channel) => ({ updateId: 'u-' + version, version, normalizedVersion: version + (channel === 'beta' ? '-beta' : ''),
  channel: channel || 'stable', changelog: 'Fixes for ' + version, downgrade, region: 'usa', targets: [0] });
const devices = [{ nodeId: 12, label: 'Sensor', batteryPowered: false }, { nodeId: 13, label: 'Lock', batteryPowered: true },
  { nodeId: 14, label: 'Plug', batteryPowered: false }, { nodeId: 15, label: 'Gone', batteryPowered: false }];
const results = {
  12: { success: true, updates: [up('1.30.0', true), up('1.40.0', true)] },                                  // only older versions
  13: { success: true, updates: [] },
  14: { success: true, updates: [up('1.50.0', true), up('1.70.0', false), up('1.62.0', false), up('1.80.0', false, 'beta')], hardwareVersion: 2 },
  15: { success: false, message: 'Unable to check for firmware updates: Z-Wave node 15 was not found' }
};

console.log('Z-Wave device firmware');

t('the newest non-downgrade version, the count of others, and older versions counted', () => {
  const r = zwFwRows(devices, results, {}).find(x => x.nodeId === 14);
  assert.strictEqual(r.newest.version, '1.80.0');
  assert.strictEqual(r.newest.channel, 'beta');
  assert.deepStrictEqual([r.newerCount, r.older, r.hardwareVersion], [3, 1, 2]);
});

t('only downgrades offered: no newer version', () => {
  const r = zwFwRows(devices, results, {}).find(x => x.nodeId === 12);
  assert.deepStrictEqual([r.newest, r.newerCount, r.older, r.error], [null, 0, 2, null]);
});

t('a failed check keeps the hub\'s message', () => {
  const r = zwFwRows(devices, results, {}).find(x => x.nodeId === 15);
  assert(/node 15 was not found/.test(r.error));
});

t('rows with a newer version first, then failed checks, then by node', () => {
  assert.deepStrictEqual(zwFwRows(devices, results, {}).map(r => r.nodeId), [14, 15, 12, 13]);
});

t('names come from the mesh table when known, else the updater label', () => {
  const rows = zwFwRows(devices, results, { 13: { name: 'Back door lock', deviceId: 41 } });
  const r13 = rows.find(x => x.nodeId === 13), r12 = rows.find(x => x.nodeId === 12);
  assert.deepStrictEqual([r13.name, r13.deviceId, r12.name, r12.deviceId], ['Back door lock', 41, 'Sensor', null]);
});

t('a node with no answer at all is a row with nothing offered', () => {
  const r = zwFwRows([{ nodeId: 20, label: 'New' }], {}, {})[0];
  assert.deepStrictEqual([r.newest, r.older, r.error], [null, 0, null]);
});

t('versions compare numerically; a beta sorts before its release', () => {
  assert(zwFwCmp('1.10.0', '1.9.0') > 0);
  assert(zwFwCmp('1.8.0-beta', '1.8.0') < 0);
  assert(zwFwCmp('2.0', '1.99.9') > 0);
  assert.strictEqual(zwFwCmp('1.4', '1.4.0'), 0);
});

t('online discovery starts at 2.5.1.138, the release that added the firmware database', () => {
  assert.strictEqual(MIN, '2.5.1.138');
});

t('the button shows on Z-Wave JS hubs with nodes, from that firmware on', () => {
  const js = { zwaveJS: true, nodeCount: 3 };
  assert.strictEqual(zwFwSupported(js, '2.5.0.159'), false);
  assert.strictEqual(zwFwSupported(js, '2.5.1.137'), false);
  assert.strictEqual(zwFwSupported(js, '2.5.1.138'), true);
  assert.strictEqual(zwFwSupported(js, '2.5.3.157'), true);
  assert.strictEqual(zwFwSupported(js, ''), true, 'unknown firmware: show it, a 404 explains');
  assert.strictEqual(zwFwSupported({ zwaveJS: false, nodeCount: 3 }, '2.5.3.157'), false, 'Z/IP');
  assert.strictEqual(zwFwSupported({ zwaveJS: true, nodeCount: 0 }, '2.5.3.157'), false, 'no nodes');
  assert.strictEqual(zwFwSupported(null, '2.5.3.157'), false);
});

console.log(`\n${pass}/${pass + fail} passed${fail ? `, ${fail} failed` : ''}`);
process.exit(fail ? 1 : 0);
