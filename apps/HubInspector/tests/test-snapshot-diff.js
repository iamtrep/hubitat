#!/usr/bin/env node
// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit test for the config snapshot comparison: computeSnapshotDiff() on two stored snapshots,
// and renderDiff() on its result. Both are EXTRACTED from hub_inspector_ui.html by name, so the
// test stays bound to the shipped code. Hub Mesh peer cases live in test-ui-fixes.js (B2-1).
//
// Run: node apps/HubInspector/tests/test-snapshot-diff.js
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
const CD = (src.match(/const CD=\{[^;]*\};/) || [])[0];
assert(CD, 'CD not found');
const tmp = path.join(os.tmpdir(), 'hd_snapdiff_' + process.pid + '.js');
fs.writeFileSync(tmp,
  'const Obf={enabled:false,nm:s=>Obf.enabled?"alias-"+String(s).length:s};\n' +
  'const els={};const document={getElementById:id=>els[id]||(els[id]={innerHTML:""})};\n' + CD + '\n' +
  ['h', 'fbytes', 'dlink', 'alink', 'computeSnapshotDiff', 'renderDiff'].map(extractFn).join('\n') +
  '\nmodule.exports={computeSnapshotDiff,renderDiff,els,Obf};');
const { computeSnapshotDiff, renderDiff, els, Obf } = require(tmp);
process.on('exit', () => { try { fs.unlinkSync(tmp); } catch (e) {} });

let pass = 0, fail = 0;
function t(n, fn) { try { fn(); pass++; console.log('  ok   ' + n); }
  catch (e) { fail++; console.log('  FAIL ' + n + '\n         ' + e.message); } }
const render = d => { renderDiff(d, 'out'); return els.out.innerHTML; };

const EVIL = '<img src=x onerror=alert(1)>';
// The stored snapshot's shape (createSnapshot), with invented names and ids.
const base = () => ({
  timestamp: '2026-01-01 10:00', timestampMs: 1000,
  hubInfo: { firmware: '2.5.3.100' },
  devices: {
    totalDevices: 3,
    allDevices: [
      { id: 1, name: 'Lamp', status: 'ACTIVE', connectionType: 'zigbee', integration: 'Zigbee' },
      { id: 2, name: 'Plug', status: 'ACTIVE', connectionType: 'zwave', integration: 'Z-Wave' },
      { id: 3, name: 'Old Sensor', status: 'ACTIVE', connectionType: 'zigbee', integration: 'Zigbee' }
    ],
    byConnectionType: { zigbee: 2, zwave: 1 }, byIntegration: { Zigbee: 2, 'Z-Wave': 1 }
  },
  apps: { totalApps: 2, userAppsList: [{ id: 'APP-10', name: 'Rule', label: 'Night', disabled: false }, { id: 'APP-11', name: 'Rule', label: 'Gone rule' }] },
  network: { zigbee: { channel: 20 }, zwave: { region: 'US' }, matter: { enabled: false }, hubMesh: { peers: [] } },
  ntpServer: 'pool.ntp.org', loadThreshold: 80,
  storage: { fileCount: 10, freeSpace: 5000000, usedBytes: 1000 },
  backups: { local: { count: 3, latestCreateTime: 'a' }, cloud: { thisHubCount: 1, hasCloudBackupEntitlements: false, hasCloudRestoreEntitlements: false } },
  security: { limitedAccess: { enabled: false, addresses: [] }, allowedSubnets: ['Not set'], hostnameRedirect: false, dnsFallback: true, cloudController: 'on' },
  code: { bundles: [{ id: 1, namespace: 'ns', name: 'b1' }], libraries: [{ id: 5, namespace: 'ns', name: 'lib', version: '1.0' }], hubVariables: [{ name: 'v1', type: 'Number' }] }
});
const changed = () => {
  const s = base();
  s.timestamp = '2026-02-01 10:00'; s.timestampMs = 2000; s.hubInfo.firmware = '2.5.3.157';
  s.devices.totalDevices = 3;
  s.devices.allDevices = [
    { id: 1, name: 'Lamp', status: 'INACTIVE', connectionType: 'zigbee', integration: 'Zigbee' },
    { id: 2, name: 'Plug', status: 'ACTIVE', connectionType: 'matter', integration: 'Matter' },
    { id: 4, name: 'New Lock', status: 'ACTIVE', connectionType: 'zwave', integration: 'Z-Wave' }
  ];
  s.devices.byConnectionType = { zigbee: 1, zwave: 1, matter: 1 }; s.devices.byIntegration = { Zigbee: 1, 'Z-Wave': 1, Matter: 1 };
  s.apps = { totalApps: 2, userAppsList: [{ id: 'APP-10', name: 'Rule', label: 'Night', disabled: true }, { id: 'APP-12', name: 'Rule', label: 'Morning' }] };
  s.network = { zigbee: { channel: 25 }, zwave: { region: 'EU' }, matter: { enabled: true }, hubMesh: { peers: [] } };
  s.ntpServer = 'time.example'; s.loadThreshold = 90;
  s.storage = { fileCount: 12, freeSpace: 4000000, usedBytes: 2000 };
  s.backups = { local: { count: 2, latestCreateTime: 'b' }, cloud: { thisHubCount: 2, hasCloudBackupEntitlements: true, hasCloudRestoreEntitlements: false } };
  s.security = { limitedAccess: { enabled: true, addresses: ['192.0.2.5'] }, allowedSubnets: ['192.0.2.0/24'], hostnameRedirect: true, dnsFallback: false, cloudController: 'off' };
  s.code = { bundles: [{ id: 2, namespace: 'ns', name: 'b2' }], libraries: [{ id: 5, namespace: 'ns', name: 'lib', version: '1.1' }, { id: 6, namespace: 'ns', name: 'lib2', version: '2' }],
    hubVariables: [{ name: 'v1', type: 'String' }, { name: 'v2', type: 'Boolean' }] };
  return s;
};

console.log('snapshot diff');

t('identical snapshots: nothing changed', () => {
  const r = computeSnapshotDiff(base(), base());
  const dc = r.deviceChanges, ac = r.appChanges;
  assert.deepStrictEqual([dc.added, dc.removed, dc.changed, ac.added, ac.removed, ac.changed], [[], [], [], [], [], []]);
  assert.deepStrictEqual([r.connectionTypeChanges, r.integrationChanges], [[], []]);
  for (const k of ['networkChanges', 'storageChanges', 'backupsChanges', 'securityChanges', 'codeChanges']) assert.strictEqual(r[k], null, k);
});

t('order of the arguments does not matter: older is the earlier timestamp', () => {
  assert.deepStrictEqual(computeSnapshotDiff(changed(), base()), computeSnapshotDiff(base(), changed()));
  assert.strictEqual(computeSnapshotDiff(changed(), base()).newer.firmware, '2.5.3.157');
});

t('devices added, removed and changed, with readable connection types', () => {
  const dc = computeSnapshotDiff(base(), changed()).deviceChanges;
  assert.deepStrictEqual(dc.added.map(d => d.id), [4]);
  assert.strictEqual(dc.added[0].connectionType, 'Z-Wave');
  assert.deepStrictEqual(dc.removed.map(d => d.id), [3]);
  const ch = Object.fromEntries(dc.changed.map(d => [d.id, d.changes]));
  assert.deepStrictEqual(ch[1], [{ field: 'status', from: 'ACTIVE', to: 'INACTIVE' }]);
  assert.deepStrictEqual(ch[2], [{ field: 'connectionType', from: 'Z-Wave', to: 'Matter' }, { field: 'integration', from: 'Z-Wave', to: 'Matter' }]);
});

t('distribution changes list only counts that moved', () => {
  const r = computeSnapshotDiff(base(), changed());
  assert.deepStrictEqual(r.connectionTypeChanges.map(c => [c.connectionType, c.from, c.to]).sort(), [['Matter', 0, 1], ['Zigbee', 2, 1]]);
  assert.deepStrictEqual(r.integrationChanges.map(c => [c.integration, c.from, c.to]).sort(), [['Matter', 0, 1], ['Zigbee', 2, 1]]);
});

t('apps added, removed and enabled state changed', () => {
  const ac = computeSnapshotDiff(base(), changed()).appChanges;
  assert.deepStrictEqual(ac.added.map(a => a.label), ['Morning']);
  assert.deepStrictEqual(ac.removed.map(a => a.label), ['Gone rule']);
  assert.deepStrictEqual(ac.changed.map(a => [a.label, a.disabled]), [['Night', true]]);
});

t('network, NTP and load threshold', () => {
  const n = computeSnapshotDiff(base(), changed()).networkChanges;
  assert.deepStrictEqual(n.zigbeeChannel, { from: 20, to: 25 });
  assert.deepStrictEqual(n.zwaveRegion, { from: 'US', to: 'EU' });
  assert.deepStrictEqual(n.matterEnabled, { from: false, to: true });
  assert.deepStrictEqual(n.ntpServer, { from: 'pool.ntp.org', to: 'time.example' });
  assert.deepStrictEqual(n.loadThreshold, { from: 80, to: 90 });
});

t('a field only one snapshot has is not a change', () => {
  const o = base(), n = changed();
  delete o.ntpServer; delete o.loadThreshold; delete o.backups; delete o.security; delete o.code; o.storage = { fileCount: null };
  const r = computeSnapshotDiff(o, n);
  assert(!('ntpServer' in (r.networkChanges || {})) && !('loadThreshold' in (r.networkChanges || {})));
  for (const k of ['storageChanges', 'backupsChanges', 'securityChanges', 'codeChanges']) assert.strictEqual(r[k], null, k);
});

t('storage, backups and security', () => {
  const r = computeSnapshotDiff(base(), changed());
  assert.deepStrictEqual(r.storageChanges, { fileCount: { from: 10, to: 12 }, freeSpace: { from: 5000000, to: 4000000 } });
  assert.deepStrictEqual(Object.keys(r.backupsChanges).sort(), ['cloudBackupEntitlement', 'cloudThisHubCount', 'latestLocal', 'localCount']);
  const s = r.securityChanges;
  assert.deepStrictEqual(s.limitedAccess, { from: false, to: true });
  assert.deepStrictEqual(s.limitedAddresses, { from: [], to: ['192.0.2.5'] });
  // The hub's "Not set" reply is not a subnet.
  assert.deepStrictEqual(s.allowedSubnets, { from: [], to: ['192.0.2.0/24'] });
  assert.deepStrictEqual([s.hostnameRedirect.to, s.dnsFallback.to, s.cloudController.to], [true, false, 'off']);
});

t('allowed addresses compared as a set', () => {
  const o = base(), n = base();
  o.security.limitedAccess.addresses = ['192.0.2.1', '192.0.2.2'];
  n.security.limitedAccess.addresses = ['192.0.2.2', '192.0.2.1'];
  assert.strictEqual(computeSnapshotDiff(o, n).securityChanges, null);
});

t('user code: bundles, libraries and hub variables', () => {
  const c = computeSnapshotDiff(base(), changed()).codeChanges;
  assert.deepStrictEqual([c.bundles.added.map(b => b.name), c.bundles.removed.map(b => b.name)], [['b2'], ['b1']]);
  assert.deepStrictEqual(c.libraries.added.map(l => l.name), ['lib2']);
  assert.deepStrictEqual(c.libraries.versionChanged.map(l => [l.name, l.from, l.to]), [['lib', '1.0', '1.1']]);
  assert.deepStrictEqual(c.hubVariables.added.map(v => v.name), ['v2']);
  assert.deepStrictEqual(c.hubVariables.typeChanged, [{ name: 'v1', from: 'Number', to: 'String' }]);
});

t('a failed library read (null) is not reported as every library removed', () => {
  const n = changed(); n.code.libraries = null;
  assert.strictEqual((computeSnapshotDiff(base(), n).codeChanges || {}).libraries, undefined);
});

console.log('snapshot diff rendering');

t('renders every kind of change', () => {
  const html = render(computeSnapshotDiff(base(), changed()));
  for (const s of ['<b>Firmware:</b> 2.5.3.100 &rarr; 2.5.3.157', 'Added (1)', 'New Lock', 'Removed (1)', 'Old Sensor', 'Changed (2)',
    'status: ACTIVE → INACTIVE', 'Connection Type Changes', 'Integration Changes', '+ <a href="/installedapp/configure/12"', '- Gone rule',
    'enabled → disabled', '<b>Zigbee Channel:</b> 20 → 25', '<b>Z-Wave Region:</b> US → EU', '<b>Matter:</b> disabled → enabled',
    'Files: 10 → 12', 'Local backup count', 'Cloud backup entitlement: no → yes', 'Limited Access: off → enabled',
    'Allowed IPs: [] → [192.0.2.5]', 'Extra Allowed Subnets', 'DNS Fallback: on → off', 'Hubitat Cloud: on → off',
    '<b>NTP Server:</b> pool.ntp.org → time.example', '<b>Hub Load Threshold:</b> 80% → 90%',
    '+ Bundle: ns/b2', '- Bundle: ns/b1', '+ Library: ns/lib2 v2', '~ Library: ns/lib v1.0 → v1.1', '+ Hub Variable: v2 (Boolean)',
    '~ Hub Variable: v1 Number → String'])
    assert(html.includes(s), 'missing: ' + s);
});

t('identical snapshots render no change lines', () => {
  const html = render(computeSnapshotDiff(base(), base()));
  assert(!/diff-item|Firmware:|Security:|User Code:|Backups:/.test(html), html);
  assert(html.includes('<b>Devices:</b> 3 &rarr; 3</div>'));
});

t('hub text is escaped', () => {
  const o = base(), n = changed();
  n.devices.allDevices.push({ id: 9, name: EVIL, status: EVIL, connectionType: EVIL, integration: EVIL });
  n.devices.byIntegration[EVIL] = 1;
  n.apps.userAppsList.push({ id: 'APP-99', name: EVIL, label: EVIL });
  o.apps.userAppsList.push({ id: 'APP-98', name: EVIL, label: EVIL });
  n.network.zwave.region = EVIL; n.ntpServer = EVIL; n.security.cloudController = EVIL;
  n.security.limitedAccess.addresses = [EVIL];
  n.code.libraries[0].version = EVIL; n.code.bundles[0].name = EVIL; n.code.hubVariables[0].type = EVIL;
  n.hubInfo.firmware = EVIL; n.timestamp = EVIL;
  const html = render(computeSnapshotDiff(o, n));
  const i = html.indexOf('<img');
  assert(i < 0, 'raw markup: …' + html.slice(Math.max(0, i - 80), i + 30));
});

t('obfuscation hides device and app names', () => {
  Obf.enabled = true;
  try {
    const html = render(computeSnapshotDiff(base(), changed()));
    assert(!/New Lock|Old Sensor|Gone rule|Morning|>Night</.test(html), 'a real name leaked');
  } finally { Obf.enabled = false; }
});

t('an error result renders as a warning only', () => {
  assert.strictEqual(render({ error: 'x<y' }), '<div class="alert a-warn">x&lt;y</div>');
});

console.log(`\n${pass}/${pass + fail} passed${fail ? `, ${fail} failed` : ''}`);
process.exit(fail ? 1 : 0);
