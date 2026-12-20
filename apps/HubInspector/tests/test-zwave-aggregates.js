#!/usr/bin/env node
// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit test for the Z-Wave Radio Capture aggregates: rcZwSummarize() rolls a capture window up
// per node for both stacks. EXTRACTED from hub_inspector_ui.html by name. The Z-Wave JS lines
// below copy the layout of lines recorded from zwaveLogsocket (zwave-js 15 text, wrapped and
// indented as the socket sends it); node numbers and values are invented.
//
// Run: node apps/HubInspector/tests/test-zwave-aggregates.js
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
const line = re => { const m = src.match(re); assert(m, 'not found: ' + re); return m[0]; };
const tmp = path.join(os.tmpdir(), 'hd_zwagg_' + process.pid + '.js');
fs.writeFileSync(tmp, 'const RC={zwave:{}};\n' + line(/const RC_ZW_SPEED=\{[^}]*\};/) + '\n' + line(/const RC_ZW_KBIT=\{[^}]*\};/) + '\n' +
  ['rcZwRawFrameToRow', 'rcZwLegacyFrameToRow', 'rcZwJsFrameToRow', 'rcZwSummarize'].map(extractFn).join('\n') + '\nmodule.exports={rcZwSummarize,rcZwJsFrameToRow,RC};');
const { rcZwSummarize, rcZwJsFrameToRow, RC } = require(tmp);
process.on('exit', () => { try { fs.unlinkSync(tmp); } catch (e) {} });

let pass = 0, fail = 0;
function t(n, fn) { try { fn(); pass++; console.log('  ok   ' + n); }
  catch (e) { fail++; console.log('  FAIL ' + n + '\n         ' + e.message); } }

const I = '\n' + ' '.repeat(33);   // the socket's continuation indent
const js = (msg, label) => JSON.stringify({ sourceLabel: label || 'DRIVER', plainTextMessage: msg, deviceId: -999, time: '2026-01-01 10:00:00.000' });
const rx = (node, rssi, inner) => js('« [Node ' + node + '] [REQ] [BridgeApplicationCommand]' + I + '│ RSSI: ' + rssi + ' dBm' + I +
  '└─[Security2CCMessageEncapsulation]' + I + '  │ sequence number: 22' + I + '  └─[' + inner + ']' + I + '      current mode:  Unsecured');
const tx = (node, cb) => js('» [Node ' + node + '] [REQ] [SendDataBridge]' + I + '│ source node id:   1' + I + '│ transmit options: 0x25' + I +
  '│ callback id:      ' + cb + I + '└─[Security2CCMessageEncapsulation]' + I + '  └─[SupervisionCCReport]');
const report = (cb, status, ms, extra) => js('« [REQ] [SendDataBridge]' + I + '  callback id:            ' + cb + I +
  '  transmit status:        ' + status + ', took ' + ms + ' ms' + (extra || ''));
const JS_LINES = [
  js('  one or more queues busy'),
  rx('014', -70, 'DoorLockCCOperationReport'),
  rx('014', -82, 'NotificationCCReport'),
  rx('013', -91, 'NotificationCCReport'),
  tx('014', 85),
  report(85, 'OK', 40, I + '  repeater node IDs:      12' + I + '  routing attempts:       1' + I + '  protocol & route speed: Z-Wave, 40 kbit/s' + I + '  ACK RSSI:               -90 dBm'),
  tx('013', 86),
  report(86, 'NoAck', 13750, I + '  routing attempts:       22' + I + '  protocol & route speed: Z-Wave, 9.6 kbit/s' + I + '  routing scheme:         Explorer Frame' + I + '  route failed here:      16 -> 13'),
  report(99, 'OK', 10),                              // its request line was dropped by the socket
  js('[Node 014] [~] [Door Lock] currentMode: 255 => 0                  [Endpoint 0]'),   // value change, not a message
  js('» [REQ] [GetBackgroundRSSI]'),
  js('« [RES] [GetBackgroundRSSI]' + I + '  channel 0: -109 dBm' + I + '  channel 1: -107 dBm'),
  js('« [RES] [GetBackgroundRSSI]' + I + '  channel 0: -101 dBm' + I + '  channel 1: -108 dBm'),
  '{not json'
];
const byNode = r => Object.fromEntries(r.nodes.map(n => [n.node, n]));

console.log('Z-Wave JS');

t('messages counted per node from the [Node NNN] tag; value changes and controller lines are not', () => {
  const n = byNode(rcZwSummarize(JS_LINES, 'js'));
  assert.deepStrictEqual(Object.keys(n).map(Number).sort(), [13, 14]);
  assert.deepStrictEqual([n[14].rx, n[14].tx, n[14].frames], [2, 1, 3]);
  assert.deepStrictEqual([n[13].rx, n[13].tx], [1, 1]);
});

t('received RSSI per node; the transmit report\'s ACK RSSI is not mixed in', () => {
  const n = byNode(rcZwSummarize(JS_LINES, 'js'));
  assert.deepStrictEqual(n[14].rssi, { n: 2, min: -82, max: -70, avg: -76 });
  assert.deepStrictEqual(n[13].rssi, { n: 1, min: -91, max: -91, avg: -91 });
});

t('transmit reports tied to the node through the callback id', () => {
  const r = rcZwSummarize(JS_LINES, 'js'), n = byNode(r);
  assert.deepStrictEqual(n[14].rep, { n: 1, fail: 0, ms: { n: 1, min: 40, max: 40, avg: 40 }, slow: 0, routed: 1, retries: 0, routeChg: 0 });
  assert.deepStrictEqual(n[13].rep, { n: 1, fail: 1, ms: { n: 1, min: 13750, max: 13750, avg: 13750 }, slow: 1, routed: 0, retries: 21, routeChg: 1 });
  assert.strictEqual(r.unattributed, 1);
});

t('a reused callback id goes to the node that sent last', () => {
  const r = rcZwSummarize([tx('014', 7), tx('013', 7), report(7, 'OK', 20)], 'js');
  assert.strictEqual(byNode(r)[13].rep.n, 1);
  assert.strictEqual(byNode(r)[14].rep, null);
});

t('command classes by the innermost one', () => {
  assert.deepStrictEqual(rcZwSummarize(JS_LINES, 'js').ccs, [{ k: 'Notification', v: 2 }, { k: 'DoorLock', v: 1 }]);
});

t('an S2 message that could not be decrypted counts as Security2', () => {
  const l = js('« [Node 014] [REQ] [BridgeApplicationCommand]' + I + '│ RSSI: -70 dBm' + I + '└─[Security2CCMessageEncapsulation] [INVALID]' + I + '    error: Security2CC_NoSPAN');
  assert.deepStrictEqual(rcZwSummarize([l], 'js').ccs, [{ k: 'Security2', v: 1 }]);
});

t('background noise per channel: last, min, avg, max', () => {
  assert.deepStrictEqual(rcZwSummarize(JS_LINES, 'js').noise, [
    { channel: 0, last: -101, n: 2, min: -109, max: -101, avg: -105 },
    { channel: 1, last: -108, n: 2, min: -108, max: -107, avg: -107 }]);
});

t('an idle mesh gives no nodes', () => {
  const r = rcZwSummarize([js('  all queues idle'), js('» [REQ] [GetBackgroundRSSI]')], 'js');
  assert.deepStrictEqual([r.nodes, r.ccs, r.unattributed], [[], [], 0]);
});

t('tail row: the [Node NNN] tag gives the node, not the frame kind', () => {
  RC.zwave.nodeById = { 14: { name: 'Front lock', deviceId: 44 } };
  try {
    const r = rcZwJsFrameToRow(rx('014', -70, 'DoorLockCCOperationReport'));
    assert.deepStrictEqual([r.dir, r.kind, r.node, r.device, r._deviceId], ['RX', 'REQ', 14, 'Front lock', 44]);
    const v = rcZwJsFrameToRow(js('  [Node 014] [~] [Door Lock] currentMode: 255 => 0                  [Endpoint 0]', 'CNTRLR'));
    assert.deepStrictEqual([v.kind, v.node], ['state', 14]);
    const n = rcZwJsFrameToRow(js('» [Node 013] No SPAN is established yet, cannot decode command.', 'CNTRLR'));
    assert.deepStrictEqual([n.dir, n.kind, n.node, n.device, n._deviceId], ['TX', 'state', 13, '', null]);
  } finally { RC.zwave.nodeById = null; }
});

t('tail row: controller lines keep their kind and no node', () => {
  const r = rcZwJsFrameToRow(report(85, 'OK', 40));
  assert.deepStrictEqual([r.dir, r.kind, r.node], ['RX', 'REQ', null]);
  assert.deepStrictEqual([rcZwJsFrameToRow(js('» [ACK]  (0x06)', 'SERIAL')).kind, rcZwJsFrameToRow(js('  all queues idle')).kind], ['ACK', 'state']);
});

console.log('Z/IP');

const zip = (o, ime) => JSON.stringify(Object.assign({ seqNo: 1, name: 'Plug', deviceId: 5, id: '10', type: 'zwaveRx', time: 't' }, o,
  { imeReport: Object.assign({ 0: [0], 1: [0, 3], 2: [0, 0, 0, 0, 3], 3: [-85, 127, 127, 127, 127], 4: [0], 5: [0] }, ime) }));

t('nodes from the hex id; RX and TX; first-hop RSSI', () => {
  const n = byNode(rcZwSummarize([zip({}), zip({ type: 'zwaveTx' }, { 3: [-60, -70, 127, 127, 127] }), zip({ id: '0D' })], 'legacy'));
  assert.deepStrictEqual(Object.keys(n).map(Number).sort((a, b) => a - b), [13, 16]);
  assert.deepStrictEqual([n[16].rx, n[16].tx], [1, 1]);
  assert.deepStrictEqual(n[16].rssi, { n: 2, min: -85, max: -60, avg: -72 });
});

t('every frame is a transmit report: time, 9.6k, repeaters, route changes; failures unknown', () => {
  const n = byNode(rcZwSummarize([
    zip({}, { 1: [1, 44], 2: [12, 0, 0, 0, 1], 0: [1] }),
    zip({}, { 1: [0, 8] })], 'legacy'));
  assert.deepStrictEqual(n[16].rep, { n: 2, fail: 0, ms: { n: 2, min: 8, max: 300, avg: 154 }, slow: 1, routed: 1, retries: 0, routeChg: 1 });
});

t('an unknown stack gives nothing', () => {
  assert.deepStrictEqual(rcZwSummarize([zip({})], 'unknown').nodes, []);
});

console.log(`\n${pass}/${pass + fail} passed${fail ? `, ${fail} failed` : ''}`);
process.exit(fail ? 1 : 0);
