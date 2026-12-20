#!/usr/bin/env node
// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Structure test for the Device Usage Audit report. The SPA builds the report from
// /api/audit/data with buildAuditHtml(); this EXTRACTS it and its helpers from
// hub_inspector_ui.html by name and runs it on made-up audit data. Checks: the cards and their
// order, one row per item in each table, as many cells per row as header columns, balanced
// markup, and that names and device text from the hub are escaped.
//
// Run: node apps/HubInspector/tests/test-audit-html.js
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
const tmp = path.join(os.tmpdir(), 'hd_audit_html_' + process.pid + '.js');
fs.writeFileSync(tmp,
  'const window={};const Obf={enabled:false,nm:s=>Obf.enabled?"alias-"+String(s).length:s};const helpBtn=k=>"";\n' +
  line(/const BADGE=\{[^\n]*\};/) + '\n' + line(/const AUDIT_CRIT_REFS = \d+;/) + '\n' +
  ['h', 'fdt', 'dlink', 'alink', 'fmtDurSec', 'auditMs', 'auditAct', 'buildAuditXref', 'buildAuditRooms', 'buildAuditHtml']
    .map(extractFn).join('\n') +
  '\nmodule.exports={buildAuditHtml,Obf,window};');
const { buildAuditHtml, Obf, window } = require(tmp);
process.on('exit', () => { try { fs.unlinkSync(tmp); } catch (e) {} });

let pass = 0, fail = 0;
function t(n, fn) { try { fn(); pass++; console.log('  ok   ' + n); }
  catch (e) { fail++; console.log('  FAIL ' + n + '\n         ' + e.message); } }

const EVIL = '<img src=x onerror=alert(1)>';
const dev = (id, o) => Object.assign({ id, name: 'Dev ' + id, deviceTypeName: 'Generic Switch', driverType: 'sys',
  appsUsing: [], appsUsingCount: 0, dashboards: [], spammyThreshold: 30, maxStates: 30, maxEvents: 100,
  lastActivityTimeMs: 1760000000000 + id * 1000 }, o);
const data = () => ({
  hubName: 'Test hub', generatedMs: 1760000000000, deviceCount: 6, scanDurationMs: 4200,
  allDevices: {
    '1': dev(1, { label: 'Hall lamp', appsUsing: [{ id: 10, label: 'Lights', disabled: false }, { id: 11, label: 'Away', disabled: true }], appsUsingCount: 2, dashboards: [{ id: 20, name: 'Main' }],
      manufacturer: 'Acme', model: 'S1', firmware: '1.2', protocol: 'ZIGBEE' }),
    '2': dev(2, { name: EVIL, manufacturer: EVIL, model: EVIL, firmware: EVIL }),
    '3': dev(3, { orphan: true, spammyThreshold: 60, appsUsing: [{ id: 10, label: 'Lights' }], appsUsingCount: 1 }),
    '4': dev(4, { parentApp: { id: 12, label: 'Integration' }, zwaveNode: { nodeId: 5, nodeState: 'OK', status: 'Alive', rtt: 12, rssi: -60, statistics: { commandsTX: 3, commandsRX: 4 } } }),
    '5': dev(5, { appsUsing: [{ id: 13, label: EVIL }], appsUsingCount: 1, dashboards: [{ id: 21, name: EVIL }], hubMeshState: { sourceHubName: 'Other hub', sourceDeviceId: 77, status: 'online' } }),
    '6': dev(6, { zwaveNode: { nodeId: 2, nodeState: 'Dead', status: EVIL, rtt: EVIL, rssi: EVIL, statistics: {} } })
  },
  rooms: [{ id: 1, name: 'Hall', deviceIds: [1, 3, 999] }, { id: 2, name: EVIL, deviceIds: [] }],
  failed: [{ id: 7, reason: EVIL }]
});

// Tables: rows in tbody and header columns, by table id.
function table(html, id) {
  const s = html.indexOf('id="' + id + '"');
  assert(s >= 0, 'table ' + id + ' missing');
  const e = html.indexOf('</table>', s);
  const tb = html.slice(s, e);
  const head = tb.slice(0, tb.indexOf('</thead>'));
  const body = tb.slice(tb.indexOf('<tbody>'));
  const rows = body.split('<tr>').slice(1);
  return { cols: (head.match(/<th[ >]/g) || []).length, rows, cells: rows.map(r => (r.match(/<td[ >]/g) || []).length) };
}
const cardIds = html => [...html.matchAll(/<div class="card" id="([^"]+)"/g)].map(m => m[1]);

console.log('audit report structure');

t('cards in order; optional ones present when their rows exist', () => {
  assert.deepStrictEqual(cardIds(buildAuditHtml(data())),
    ['summary', 'unref', 'orphans', 'tuned', 'critical', 'inventory', 'rooms', 'zwjs', 'hubmesh', 'apps', 'dashboards', 'all', 'failed']);
});

t('no Z-Wave JS, Hub Mesh or failed cards without their rows', () => {
  const d = data();
  delete d.allDevices['4'].zwaveNode; delete d.allDevices['6'].zwaveNode; delete d.allDevices['5'].hubMeshState; d.failed = [];
  const ids = cardIds(buildAuditHtml(d));
  ['zwjs', 'hubmesh', 'failed'].forEach(k => assert(!ids.includes(k), k + ' should be absent'));
});

t('every row has as many cells as its header has columns', () => {
  const html = buildAuditHtml(data());
  ['t_unref', 't_tuned', 't_crit', 't_inv', 't_rooms', 't_zwjs', 't_hubmesh', 't_apps', 't_dash', 't_all'].forEach(id => {
    const tb = table(html, id);
    assert(tb.rows.length > 0, id + ': no rows');
    tb.cells.forEach((c, i) => assert.strictEqual(c, tb.cols, id + ' row ' + i + ': ' + c + ' cells, ' + tb.cols + ' columns'));
  });
});

t('row counts match the data', () => {
  const html = buildAuditHtml(data());
  assert.strictEqual(table(html, 't_all').rows.length, 6);
  assert.strictEqual(table(html, 't_inv').rows.length, 6);
  assert.strictEqual(table(html, 't_zwjs').rows.length, 2);
  assert.strictEqual(table(html, 't_hubmesh').rows.length, 1);
  // Unreferenced: no app, no dashboard, no parent app (2 and 6).
  assert.strictEqual(table(html, 't_unref').rows.length, 2);
  // Tuned: device 3 diverges from the fleet's spammyThreshold.
  assert.strictEqual(table(html, 't_tuned').rows.length, 1);
  // Rooms: Hall, the empty room, and Unassigned; id 999 was never scanned and is dropped.
  assert.strictEqual(table(html, 't_rooms').rows.length, 3);
  // Apps: Lights, Away, the evil-named one; the parent app is not a subscriber.
  assert.strictEqual(table(html, 't_apps').rows.length, 3);
  assert.strictEqual(table(html, 't_dash').rows.length, 2);
});

t('summary counts', () => {
  const html = buildAuditHtml(data());
  const sum = html.slice(html.indexOf('id="summary"'), html.indexOf('id="unref"'));
  const v = l => (sum.match(new RegExp('m-l">' + l + '</div><div class="m-v"[^>]*>([^<]*)<')) || [])[1];
  assert.strictEqual(v('Devices'), '6');
  assert.strictEqual(v('Unreferenced'), '2');
  assert.strictEqual(v('Mesh orphans'), '1');
});

t('markup is balanced', () => {
  const html = buildAuditHtml(data());
  for (const tag of ['table', 'thead', 'tbody', 'tr', 'details', 'summary', 'a', 's', 'code']) {
    const o = (html.match(new RegExp('<' + tag + '[ >]', 'g')) || []).length;
    const c = (html.match(new RegExp('</' + tag + '>', 'g')) || []).length;
    assert.strictEqual(o, c, '<' + tag + '>: ' + o + ' open, ' + c + ' closed');
  }
  const divO = (html.match(/<div[ >]/g) || []).length, divC = (html.match(/<\/div>/g) || []).length;
  assert.strictEqual(divO, divC, '<div>: ' + divO + ' open, ' + divC + ' closed');
});

t('hub text is escaped everywhere', () => {
  const html = buildAuditHtml(data());
  { const i = html.indexOf("<img"); assert(i < 0, "raw markup from hub data reached the report: …" + html.slice(Math.max(0, i - 120), i + 40)); }
  assert(html.includes('&lt;img src=x onerror=alert(1)&gt;'));
});

t('disabled app shown struck through in the device row', () => {
  const html = buildAuditHtml(data());
  assert(/<s class="muted"[^>]*><a href="\/installedapp\/configure\/11"[^>]*>Away<\/a><\/s>/.test(html));
});

t('obfuscation replaces device, app and dashboard names', () => {
  Obf.enabled = true;
  try {
    const html = buildAuditHtml(data());
    assert(!/Hall lamp|>Lights<|>Main</.test(html), 'a real name leaked with obfuscation on');
  } finally { Obf.enabled = false; }
});

t('CSV rows keep the real names for the local export', () => {
  buildAuditHtml(data());
  assert.strictEqual(window._auditInventory.length, 6);
  assert.strictEqual(window._auditDeviceDetail.length, 6);
  const r1 = window._auditDeviceDetail.find(r => r.id === 1);
  assert.strictEqual(r1.label, 'Hall lamp');
  assert.strictEqual(r1.apps, '10; 11');
});

console.log(`\n${pass}/${pass + fail} passed${fail ? `, ${fail} failed` : ''}`);
process.exit(fail ? 1 : 0);
