#!/usr/bin/env node
// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit tests for the Matter fabric view (matterFabricView) and the pairing-failure hints
// (matterPairingHints). Extracts the shipped functions from the SPA, as the other derivation
// tests do. Fabric ids, node ids and hosts below are made up; the shapes are those the hub's
// mDNS search and Matter Details return.
'use strict';
const fs = require('fs');
const os = require('os');
const path = require('path');
const assert = require('assert');

const src = fs.readFileSync(path.join(__dirname, '..', 'hub_inspector_ui.html'), 'utf8');

function extractBlock(prefix) {
  const start = src.indexOf(prefix);
  assert(start >= 0, 'not found in HTML: ' + prefix);
  const braceOpen = src.indexOf('{', start);
  let depth = 0, i = braceOpen;
  for (; i < src.length; i++) {
    if (src[i] === '{') depth++;
    else if (src[i] === '}') { depth--; if (depth === 0) { i++; break; } }
  }
  if (src[i] === ';') i++;
  return src.slice(start, i);
}
function extractLine(prefix) {
  const start = src.indexOf(prefix);
  assert(start >= 0, 'not found in HTML: ' + prefix);
  return src.slice(start, src.indexOf('\n', start));
}

const harness = [
  extractBlock('function stripAnsi('),
  extractBlock('const MATTER_NOC_STATUS='),
  extractBlock('function matterPairingHints('),
  src.slice(src.indexOf('const MATTER_LIVENESS_GRACE_MS='), src.indexOf('function matterLivenessTriage(')),
  extractBlock('function matterLivenessTriage('),
  extractBlock('function matterControllerHosts('),
  extractBlock('function matterEui64Mac('),
  extractBlock('const MH_T='),
  extractBlock('function matterHealth('),
  extractBlock('function matterBorderRouters('),
  extractBlock('function matterFabricView('),
  extractBlock('const MATTER_RADIO_BASIS='),
  'module.exports = { MATTER_RADIO_BASIS, matterPairingHints, matterLivenessTriage, matterFabricView, matterEui64Mac, matterBorderRouters, matterHealth };'
].join('\n');
const tmp = path.join(os.tmpdir(), 'hd_matter_fabrics_' + process.pid + '.js');
fs.writeFileSync(tmp, harness);
const M = require(tmp);
process.on('exit', () => { try { fs.unlinkSync(tmp); } catch (e) {} });

let pass = 0, fail = 0;
function t(name, fn){ try { fn(); pass++; console.log('  ok   ' + name); }
  catch (e) { fail++; console.log('  FAIL ' + name + '\n         ' + e.message); } }

// ---- Fixture -------------------------------------------------------------------------------
const OUR = '1111111111111111', APPLE = '2222222222222222', OLD = '3333333333333333', HA = '4444444444444444';
const hex = n => n.toString(16).toUpperCase().padStart(16, '0');
const rec = (cfid, node, server, opt = {}) => ({
  name: cfid + '-' + hex(node), server,
  ip4: opt.wifi ? ['192.0.2.10'] : [], ip6: ['fd00::1'],
  txt: opt.wifi ? { T: '1' } : { SII: '800', SAI: '2000', SAT: '4000' }
});
const scan = {
  ourFabric: OUR.toLowerCase(),          // case must not matter
  fabricNames: { [APPLE]: 'Apple Home' },
  details: { devices: [
    { id: 1, name: 'Plug A', nodeId: 3010, online: true },
    { id: 2, name: 'Sensor B', nodeId: 3011, online: false },
    { id: 3, name: 'Plug C', nodeId: 3012, online: false },
    { id: 4, name: 'Sensor D', nodeId: 3013, online: false },
    { id: 5, name: 'Sensor E', nodeId: 3014, online: false },
    { id: 6, name: 'Plug F', nodeId: 3015, online: true }
  ]},
  matterDevices: [1, 2, 3, 4, 5, 6, 7].map(id => ({ id, name: 'dev' + id })),
  operational: [
    rec(OUR, 3010, 'hostA.local.'), rec(APPLE, 0x41, 'hostA.local.'),
    rec(OUR, 3011, 'hostB.local.'),
    rec(APPLE, 0x42, 'hostC.local.', { wifi: true }), rec(OLD, 0x99, 'hostC.local.', { wifi: true }),
    rec(OLD, 3013, 'hostD.local.'),
    // Controllers' own records: another hub (IPv6 only, EUI-64 of its MAC 02:00:5E:10:20:30),
    // Home Assistant (shares its IPv4), an Apple home hub (shares a random IPv6).
    { name: OLD + '-' + hex(0x1B669), server: 'HUBMAC.local.', ip4: [], ip6: ['fe80:0:0:0:0000:5eff:fe10:2030'], txt: { T: '2' } },
    { name: HA + '-' + hex(0x1B669), server: 'B271.local.', ip4: ['192.0.2.226'], ip6: [], txt: { T: '6' } },
    { name: APPLE + '-' + hex(0x4411E11), server: '11B7.local.', ip4: [], ip6: ['FD00::CE:257B:23FB:D056'], txt: { T: '2' } },
    { name: 'not-a-matter-name', server: 'x.local.', ip4: [], ip6: [], txt: {} }
  ],
  commissionable: [ { name: 'ABCD', server: 'hostC.local.', ip4: ['192.0.2.10'], ip6: [], txt: { CM: '2', VP: '4874+1' } } ],
  seen: { '3': { server: 'hostC.local.', fabrics: [OUR, APPLE], at: 1 }, '99': { server: 'gone.local.' } },
  controllerHosts: [
    { type: '_hubitat._tcp', name: 'Hubitat Upstairs', server: 'HUB-UPSTAIRS.local.', ip4: ['192.0.2.213'], ip6: [], txt: { name: 'Upstairs', id: '02:00:5E:10:20:30' } },
    { type: '_home-assistant._tcp', name: 'Home HA', server: 'x.local.', ip4: ['192.0.2.226'], ip6: [], txt: { location_name: 'Home HA' } },
    { type: '_companion-link._tcp', name: 'HomePod Kitchen', server: 'HomePod.local.', ip4: ['192.0.2.225'], ip6: ['fd00::ce:257b:23fb:d056'], txt: {} },
    { type: '_companion-link._tcp', name: 'iPad', server: 'iPad.local.', ip4: ['192.0.2.177'], ip6: [], txt: {} },
    { type: '_unknown._tcp', name: 'ignored', ip4: ['192.0.2.161'], ip6: [], txt: {} }
  ]
};
const v = M.matterFabricView(scan);
const dev = id => v.devices.find(d => d.id === id);

console.log('matterFabricView');
t('online device on our fabric: ok, with every fabric of its host', () => {
  assert.strictEqual(dev(1).status, 'ok');
  assert.deepStrictEqual(dev(1).fabrics.sort(), [OUR, APPLE].sort());
  assert.deepStrictEqual(dev(1).otherFabrics, [APPLE]);
  assert.strictEqual(dev(1).server, 'hostA.local.');
  assert.strictEqual(dev(1).thread, true);
});
t('offline device still advertising on our fabric: advertising', () => {
  assert.strictEqual(dev(2).status, 'advertising');
});
t('offline device found through its remembered host: other-fabrics', () => {
  assert.strictEqual(dev(3).status, 'other-fabrics');
  assert.deepStrictEqual(dev(3).otherFabrics.sort(), [APPLE, OLD].sort());
  assert.strictEqual(dev(3).onOurFabric, false);
  assert.strictEqual(dev(3).thread, false);
  assert.strictEqual(dev(3).pairingWindow, 2);
});
t('offline device whose node id advertises on another fabric: same-node', () => {
  assert.strictEqual(dev(4).status, 'same-node');
  assert.deepStrictEqual(dev(4).sameNodeFabrics, [OLD]);
});
t('offline device with no record and no memory: not-seen', () => {
  assert.strictEqual(dev(5).status, 'not-seen');
  assert.strictEqual(dev(5).thread, null);
  assert.strictEqual(dev(5).pairingWindow, null);
});
t('online device the search does not list: online-unlisted, on our fabric by its session', () => {
  assert.strictEqual(dev(6).status, 'online-unlisted');
  assert.deepStrictEqual(dev(6).fabrics, [OUR]);
  assert.strictEqual(dev(6).onOurFabric, true);
  assert.strictEqual(dev(6).ourFabricBySession, true);
  assert.strictEqual(dev(1).ourFabricBySession, false);   // found by its record, not by session
});
t('an offline device is never put on our fabric without a record', () => {
  assert.strictEqual(dev(3).fabrics.includes(OUR), false);
  assert.strictEqual(dev(5).fabrics.length, 0);
});
t('radio: the host name decides first, then SII/SAI, then IPv4', () => {
  // A Wi-Fi or Ethernet node names its host by its 48-bit MAC (12 hex digits), a Thread node by
  // its 64-bit extended address (16). A Wi-Fi node can answer with IPv6 addresses only.
  const one = (server, ip4, ip6, txt) => M.matterFabricView({
    ourFabric: OUR, details: { devices: [{ id: 1, name: 'x', nodeId: 1, online: true }] }, matterDevices: [],
    operational: [{ name: OUR + '-' + hex(1), server, ip4, ip6, txt }], commissionable: [], seen: {}, controllerHosts: []
  }).devices[0];
  const is = (d, thread, basis) => { assert.strictEqual(d.thread, thread); assert.strictEqual(d.radioBasis, basis); };
  is(one('96FE92E0EB95.local.', [], ['fd00::2'], { T: '1' }), false, 'mac-host');
  is(one('96FE92E0EB95.local.', [], ['fd00::2'], { SII: '800' }), false, 'mac-host');
  is(one('5A24446DCCC3E050.local.', [], ['fd00::3'], { SII: '800', SAI: '2000' }), true, 'thread-keys');
  is(one('5A24446DCCC3E050.local.', [], ['fd00::3'], {}), true, 'thread-host');
  is(one('B2719AA85B860000.local.', ['192.0.2.226'], [], { T: '1' }), false, 'ipv4');
  is(one('kasa-plug.local.', [], ['fd00::4'], { T: '1' }), null, null);
});
t('radio: scrubbed real scans label every host as independent evidence does', () => {
  // fixtures/matter-scans-lan.json: real _matter._tcp records (scrubbed) whose radio is known
  // from evidence the rule does not use; includes a Wi-Fi host that answered IPv6 only and one
  // whose IPv4 the hub's search dropped.
  const fx = JSON.parse(fs.readFileSync(path.join(__dirname, 'fixtures', 'matter-scans-lan.json'), 'utf8'));
  const wrong = [];
  fx.scans.forEach(s => {
    const seen = {}, devices = s.hosts.map((h, i) => { seen[String(i + 1)] = { server: h.server }; return { id: i + 1, name: h.server, nodeId: null, online: false }; });
    const view = M.matterFabricView({ ourFabric: OUR, details: { devices }, matterDevices: [], operational: s.operational,
      commissionable: [], seen, controllerHosts: [] });
    s.hosts.forEach((h, i) => {
      const d = view.devices.find(x => x.id === i + 1), got = d.thread;
      if (got !== (h.expect === 'thread')) wrong.push(s.source + ' ' + h.server + ' expected ' + h.expect + ', got ' + got);
      if (!M.MATTER_RADIO_BASIS[d.radioBasis]) wrong.push(s.source + ' ' + h.server + ' has no hover text for ' + d.radioBasis);
    });
  });
  assert.deepStrictEqual(wrong, []);
});
t('a Matter device absent from Matter Details is reported missing', () => {
  assert.deepStrictEqual(v.missing.map(d => d.id), [7]);
});
t('fabrics: ours first, user names applied', () => {
  assert.strictEqual(v.fabrics[0].cfid, OUR);
  assert.strictEqual(v.fabrics[0].ours, true);
  assert.strictEqual(v.fabrics.find(f => f.cfid === APPLE).name, 'Apple Home');
  assert.strictEqual(v.fabrics.find(f => f.cfid === OLD).name, '');
});
t('member hosts: a hub by the MAC in its EUI-64 IPv6, HA by IPv4, an Apple device by IPv6 (case-insensitive)', () => {
  const by = c => v.fabrics.find(f => f.cfid === c).hosts;
  assert.deepStrictEqual(by(OLD), ['Hubitat Upstairs']);
  assert.deepStrictEqual(by(HA), ['Home Assistant Home HA']);
  assert.deepStrictEqual(by(APPLE), ['Apple device HomePod Kitchen']);
  assert.deepStrictEqual(by(OUR), []);
});
t('device records name no host (no shared address with an announcing host)', () => {
  assert(v.fabrics.every(f => !f.hosts.some(c => /iPad|ignored/.test(c))));
});
t('no fabric gets a name the user did not give', () => {
  assert(v.fabrics.every(f => f.ours || f.name === '' || f.cfid === APPLE));
  assert(!('likely' in v.fabrics[1]) && !('controllers' in v.fabrics[1]));
});
t('unknown nodes: on our fabric, no device in Matter Details, hub\'s own record left out', () => {
  const w = M.matterFabricView({ ourFabric: OUR,
    details: { ipAddresses: [{ interface: 'eth0', address: 'fd00:db8::1' }], devices: [{ id: 1, name: 'A', online: true, nodeId: 5 }] },
    operational: [
      { name: OUR + '-' + hex(5), server: 'a.local.', ip4: ['192.0.2.5'], ip6: [], txt: {} },
      { name: OUR + '-' + hex(0x1B669), server: 'hub.local.', ip4: [], ip6: ['FD00:DB8::1'], txt: {} },
      { name: OUR + '-' + hex(0x1B66A), server: '', ip4: [], ip6: [], txt: { T: '2' } },
      { name: OUR + '-' + hex(42), server: 'plug.local.', ip4: ['192.0.2.42'], ip6: [], txt: {} },
      { name: APPLE + '-' + hex(7), server: 'plug.local.', ip4: ['192.0.2.42'], ip6: [], txt: {} },
      { name: APPLE + '-' + hex(43), server: 'other.local.', ip4: [], ip6: [], txt: {} }
    ] });
  assert.strictEqual(w.unknownNodes.length, 1);
  assert.strictEqual(w.unknownNodes[0].nodeId, '42');
  assert.strictEqual(w.unknownNodes[0].ip, '192.0.2.42');
  assert.deepStrictEqual(w.unknownNodes[0].fabrics, [OUR, APPLE]);
});
t('matterEui64Mac: EUI-64 to MAC, random interface ids give null', () => {
  assert.strictEqual(M.matterEui64Mac('fe80:0:0:0:0000:5eff:fe10:2030'), '02:00:5e:10:20:30');
  assert.strictEqual(M.matterEui64Mac('fd00:db8:1:2:ce:257b:23fb:d056'), null);
  assert.strictEqual(M.matterEui64Mac('fe80::1'), null);
  assert.strictEqual(M.matterEui64Mac(null), null);
});
t('fabrics: hub device counts and record counts', () => {
  const by = c => v.fabrics.find(f => f.cfid === c);
  assert.strictEqual(by(OUR).hubDevices, 3);     // devices 1 and 2 by record, 6 by session
  assert.strictEqual(by(APPLE).hubDevices, 2);   // devices 1 and 3
  assert.strictEqual(by(OLD).hubDevices, 1);     // device 3; device 4 matches by node id only, not by host
  assert.strictEqual(by(OUR).records, 2);
});
t('records with a name that is not <fabric>-<node> are ignored', () => {
  assert.strictEqual(v.fabrics.length, 4);
});
t('empty or partial payloads do not throw', () => {
  const e = M.matterFabricView({});
  assert.deepStrictEqual([e.devices, e.missing, e.fabrics], [[], [], []]);
  const n = M.matterFabricView({ details: { devices: [{ id: 1, name: 'x', nodeId: null, online: false }] } });
  assert.strictEqual(n.devices[0].status, 'not-seen');
});

console.log('\nmatterPairingHints');
t('status 5 on the NOC: no free controller slot, with timestamp', () => {
  const h = M.matterPairingHints(['[1797647106.818] [968:4288] [CTL] Device returned status 5 on receiving the NOC']);
  assert.strictEqual(h.length, 1);
  assert.strictEqual(h[0].key, 'noc-status-5');
  assert.strictEqual(h[0].epoch, 1797647106818);
  assert(/no free controller slot/.test(h[0].text));
});
t('status 0 is a success and gives no hint', () => {
  assert.deepStrictEqual(M.matterPairingHints(['[1.000] [1:2] [CTL] Device returned status 0 on receiving the NOC']), []);
});
t('status 9: already on this fabric', () => {
  assert.strictEqual(M.matterPairingHints(['Device returned status 9 on receiving the NOC'])[0].key, 'noc-status-9');
});
t('other statuses name the status', () => {
  const h = M.matterPairingHints(['Device returned status 3 on receiving the NOC']);
  assert(/status 3, InvalidNOC/.test(h[0].text));
});
t('Add NOC failed with No memory maps to the full table', () => {
  const h = M.matterPairingHints(['[2.5] [1:2] [CTL] Add NOC failed with error src/controller/CHIPDeviceController.cpp:1: CHIP Error 0x0000000B: No memory']);
  assert.strictEqual(h[0].key, 'noc-status-5');
});
t('fabric-exists texts map to already on this fabric', () => {
  const h = M.matterPairingHints([
    'Pairing failed: code 126 (Trying to add a NOC for a fabric that already exists)',
    'Add NOC failed with error x: CHIP Error 0x0000007E: fabric exists'
  ]);
  assert.deepStrictEqual(h.map(x => x.key), ['noc-status-9', 'noc-status-9']);
});
t('ANSI colour codes are stripped before matching', () => {
  const h = M.matterPairingHints(['\x1b[0;31m[3.1] [1:2] [CTL] Device returned status 5 on receiving the NOC\x1b[0m']);
  assert.strictEqual(h.length, 1);
  assert(!/\x1b/.test(h[0].line));
});
t('unrelated lines and a bare No memory give nothing', () => {
  assert.deepStrictEqual(M.matterPairingHints(['[1.0] [1:2] [DMG] CHIP Error 0x0000000B: No memory', 'hello', '']), []);
});
t('border routers: readable TXT kept, mangled binary values dropped, networks listed once', () => {
  const b = M.matterBorderRouters([
    { name: 'HomePod Kitchen', server: 'hp.local.', ip4: ['192.0.2.225'], ip6: [], txt: { vn: 'Apple', mn: 'BorderRouter', nn: 'MyHome1', xp: '\r)F\uFFFD\uFFFD\u0018H' } },
    { name: 'Apple TV', server: 'tv.local.', ip4: [], ip6: ['fd00::1'], txt: { vn: 'Apple', mn: 'BorderRouter', nn: 'MyHome1' } },
    { name: 'Nest Hub', server: 'n.local.', ip4: [], ip6: [], txt: { vn: 'Google', nn: '\uFFFDbad' } }]);
  assert.deepStrictEqual(b.routers.map(r => [r.name, r.vendor, r.network, r.ip]),
    [['Apple TV', 'Apple', 'MyHome1', 'fd00::1'], ['HomePod Kitchen', 'Apple', 'MyHome1', '192.0.2.225'], ['Nest Hub', 'Google', '', null]]);
  assert.deepStrictEqual(b.networks, ['MyHome1']);
  assert.deepStrictEqual(M.matterBorderRouters(null), { routers: [], networks: [] });
});
t('hint text names the device for a known node, links it, and escapes the rest', () => {
  const f = new Function('RC', 'h', 'dlink', extractBlock('function rcMatterHintText(') + '; return rcMatterHintText;');
  const esc = x => String(x).replace(/&/g, '&amp;').replace(/</g, '&lt;');
  const link = (id, name) => '<a href="/device/edit/' + id + '">' + esc(name) + '</a>';
  const RC = { matter: { deviceByNode: new Map([[3176, { id: 578, name: 'Plug <Fence>' }]]) } };
  const fn = f(RC, esc, link);
  assert.strictEqual(fn({ node: '3176', text: 'Node 3176 stopped reporting.' }),
    '<a href="/device/edit/578">Plug &lt;Fence></a> (node 3176) stopped reporting.');
  assert.strictEqual(fn({ node: '31', text: 'Node 3176 stopped & more' }), 'Node 3176 stopped &amp; more');
  assert.strictEqual(fn({ node: null, text: 'a < b' }), 'a &lt; b');
});
t('fabric names follow the obfuscation setting; this hub and unnamed fabrics stay as they are', () => {
  const f = new Function(extractBlock('function makeObf(') + ';' + extractBlock('function matterFabricName(') +
    '; const Obf = makeObf(); return { Obf, matterFabricName };');
  const { Obf, matterFabricName } = f();
  const view = { fabrics: [{ cfid: 'AA', ours: true, name: '' }, { cfid: 'BB', name: 'Apple Home' }, { cfid: 'CC', name: '' }] };
  assert.strictEqual(matterFabricName(view, 'BB'), 'Apple Home');
  Obf.enabled = true;
  const alias = matterFabricName(view, 'BB');
  assert.notStrictEqual(alias, 'Apple Home');
  assert.match(alias, /^[a-z]+-[a-z]+/);
  assert.strictEqual(matterFabricName(view, 'AA'), 'This hub');
  assert.strictEqual(matterFabricName(view, 'CC'), 'CC');
  assert.strictEqual(Obf.scrub('Apple device Apple Home'), 'Apple device ' + alias);
});
// matterHealth is a port of the host's Matter log analyser; it matched that analyser on its
// fixtures and four real captures. These cases pin each rule.
const LIVE = (n, ms) => '[1166:1268] Refresh LivenessCheckTime for ' + ms + ' milliseconds with SubscriptionId = 0x1 Peer = 01:' + n;
const SUBEST = n => '[1166:1268] Subscription established in 45ms with SubscriptionID = 0x2 MinInterval = 0s MaxInterval = 60s Peer = 01:' + n;
t('matterHealth: a device with steady liveness is OK', () => {
  const r = M.matterHealth([LIVE('00000000000000AA', 60000), 'x', 'y']);
  assert.deepStrictEqual(r.peers.map(p => [p.nodeId, p.verdict, p.livenessS]), [['170', 'OK', 60]]);
});
t('matterHealth: 3 subscriptions is churn (WARN); stale liveness counted in lines', () => {
  const r = M.matterHealth([SUBEST('00000000000000AA'), SUBEST('00000000000000AA'), SUBEST('00000000000000AA')]);
  assert.deepStrictEqual(r.peers[0].signals.map(s => s.id), ['subscription_churn']);
  assert.strictEqual(r.peers[0].verdict, 'WARN');
  const filler = Array.from({ length: 10 }, (_, i) => 'line ' + i);
  const s = M.matterHealth([LIVE('00000000000000BB', 2000), ...filler, LIVE('00000000000000CC', 2000)]);
  assert.deepStrictEqual(s.peers.map(p => [p.nodeId, p.signals.map(x => x.id)]), [['187', ['liveness_stale']], ['204', []]]);
});
t('matterHealth: with timestamps, liveness is judged in seconds, not lines', () => {
  const at = (t, x) => '[' + t + '.000] ' + x;
  const filler = Array.from({ length: 1000 }, (_, i) => at(1797684000, 'busy ' + i));
  const fresh = M.matterHealth([at(1797684000, LIVE('0D', 344000)), ...filler, at(1797684278, 'end')]);
  assert.deepStrictEqual(fresh.peers[0].signals, []);
  const late = M.matterHealth([at(1797684000, LIVE('0D', 344000)), at(1797684700, 'end')]);
  assert.deepStrictEqual(late.peers[0].signals.map(s => s.id), ['liveness_stale']);
});
t('matterHealth: a report under an unknown subscription is BROKEN for the sending node', () => {
  const r = M.matterHealth([
    '[1166:1043] >>> [E:100r S:7 M:5] (S) Msg RX from 1:0000000000000C6A [3D3C] to 000000000001B669 --- Type 0001:05 (IM:ReportData) (B:70)',
    '[1166:1043] Received report with invalid subscriptionId 123']);
  assert.deepStrictEqual(r.peers.map(p => [p.nodeId, p.verdict]), [['3178', 'BROKEN']]);
});
t('matterHealth: 3 nodes stale together is mass silence; address lookups counted', () => {
  const filler = Array.from({ length: 10 }, (_, i) => 'line ' + i);
  const r = M.matterHealth([LIVE('0A', 1000), LIVE('0B', 1000), LIVE('0C', 1000), ...filler, '[1:2] Failed to get device address.']);
  assert.strictEqual(r.fabric.mass_silence, true);
  assert.strictEqual(r.fabric.address_lookup_fail, 1);
});
// Lines below are as the hub logged them (2.5.3.155), addresses replaced.
t('wrong setup code: PASE failure with 0xAC', () => {
  const h = M.matterPairingHints(['[1797682538.133] [968:1043] [SC] Failed during PASE session setup: src/crypto/CHIPCryptoPALOpenSSL.cpp:1059: CHIP Error 0x000000AC: Internal error']);
  assert.deepStrictEqual(h.map(x => x.key), ['pase-wrong-code']);
  assert(/refused the setup code/.test(h[0].text));
});
t('resubscribe delay: a long wait is explained in minutes or hours, a quick retry is not', () => {
  const h = M.matterPairingHints([
    '[1.0] [1:2] [DMG] Will try to resubscribe to 01:0000000000000C68 at retry index 9 after 4330715ms due to error src/app/ReadClient.cpp:1044: CHIP Error 0x00000032: Timeout',
    '[1781266088.130] [2985:3039] [DMG] Will try to resubscribe to 01:0000000000000BC1 at retry index 0 after 0ms due to error src/app/ReadClient.cpp:1044: CHIP Error 0x00000032: Timeout']);
  assert.strictEqual(h.length, 1);
  assert.strictEqual(h[0].node, '3176');
  assert(/1\.2 h/.test(h[0].text), h[0].text);
});
t('liveness timeout and failed operational discovery name the node', () => {
  const h = M.matterPairingHints([
    '[1781266088.129] [2985:3039] [DMG] Subscription Liveness timeout with SubscriptionID = 0xfbda868a, Peer = 01:0000000000000BC1',
    '[1.0] [1166:1268] OperationalSessionSetup[1:0000000000000C68]: operational discovery failed: src/lib/address_resolve/AddressResolve_DefaultImpl.cpp:124: CHIP Error 0x00000032: Timeout']);
  assert.deepStrictEqual(h.map(x => [x.key, x.node]), [['liveness', '3009'], ['unreachable', '3176']]);
});
t('routine lines give nothing', () => {
  assert.deepStrictEqual(M.matterPairingHints([
    '[1781260801.483] [2985:29149] [CTL] Failed to get device address.',
    '[1.0] [1:2] [DMG] Refresh LivenessCheckTime for 2000 milliseconds with SubscriptionId = 0x1 Peer = 01:0000000000000C09',
    '[1797682537.148] [968:12884] [CTL] Setup-code discovery timeout is 60 seconds',
    '[1797681905.6] [968:1] [CTL] Failed to unpair the device.',
    '[1797681339.804] [968:11227] [CTL] Failed to get commissionee device: src/controller/java/CHIPDeviceController-JNI.cpp:1536: CHIP Error 0x00000003: Incorrect state']), []);
});

// ---- Liveness triage (HI-8) -----------------------------------------------------------------
// Line shapes as the hub logs them (2.5.3.155-157); node 0BC1 = 3009, 0BC2 = 3010, 0BC3 = 3011.
const T0 = 1797700000;
const tmo = (s, n) => '[' + (T0 + s) + '.100] [1:2] [DMG] Subscription Liveness timeout with SubscriptionID = 0xfbda868a, Peer = 01:0000000000000' + n;
const est = (s, n) => '[' + (T0 + s) + '.200] [1:2] [DMG] Subscription established in 444ms with SubscriptionID = 0xe1a471b6 MinInterval = 0s MaxInterval = 65535s Peer = 01:0000000000000' + n;
const tri = (st, lines, nowS) => M.matterLivenessTriage(st, M.matterPairingHints(lines), (T0 + nowS) * 1000);
t('liveness: a timeout followed by a reconnect reports nothing, then or later', () => {
  const st = {};
  assert.deepStrictEqual(tri(st, [tmo(0, 'BC1'), est(3, 'BC1')], 3), []);
  assert.deepStrictEqual(tri(st, [], 3600), []);
});
t('liveness: no reconnect within 5 minutes of hub time is one problem naming the node', () => {
  const st = {};
  assert.deepStrictEqual(tri(st, [tmo(0, 'BC1')], 1), []);
  assert.deepStrictEqual(tri(st, [], 299), []);
  const h = tri(st, [], 301);
  assert.deepStrictEqual(h.map(x => [x.key, x.node, x.epoch]), [['liveness', '3009', (T0 * 1000) + 100]]);
  assert(/not reconnected within 5 minutes/.test(h[0].text));
  assert.deepStrictEqual(tri(st, [], 900), [], 'reported once');
});
t('liveness: a backlog read late judges by the hub clock, not by arrival', () => {
  const h = tri({}, [tmo(0, 'BC1'), est(2, 'BC1'), tmo(10, 'BC2')], 3600);
  assert.deepStrictEqual(h.map(x => [x.key, x.node]), [['liveness', '3010']]);
});
t('liveness: the third timeout of one node within an hour warns even when each reconnects', () => {
  const st = {};
  assert.deepStrictEqual(tri(st, [tmo(0, 'BC1'), est(2, 'BC1'), tmo(1200, 'BC1'), est(1202, 'BC1')], 1202), []);
  const h = tri(st, [tmo(2400, 'BC1'), est(2402, 'BC1')], 2402);
  assert.deepStrictEqual(h.map(x => [x.key, x.node]), [['liveness-repeat', '3009']]);
  assert(/3 times in the last hour/.test(h[0].text));
  assert.deepStrictEqual(tri({}, [tmo(0, 'BC1'), tmo(1800, 'BC1'), tmo(3700, 'BC1'), est(3701, 'BC1')], 3701), [], 'two within the hour');
});
t('liveness: three nodes within a minute are one network event, reported once', () => {
  const st = {};
  const h = tri(st, [tmo(0, 'BC1'), tmo(20, 'BC2'), tmo(40, 'BC3'), est(45, 'BC1'), est(45, 'BC2'), est(45, 'BC3')], 45);
  assert.deepStrictEqual(h.map(x => [x.key, x.node]), [['liveness-group', null]]);
  assert(/^3 Matter devices stopped reporting within a minute/.test(h[0].text));
  assert.deepStrictEqual(tri({}, [tmo(0, 'BC1'), tmo(30, 'BC2'), tmo(90, 'BC3')], 95).filter(x => x.key === 'liveness-group'), [], 'spread over 90 s');
});
t('liveness: other problems pass through untouched', () => {
  const h = tri({}, ['[1.0] [1166:1268] OperationalSessionSetup[1:0000000000000C68]: operational discovery failed: src/lib/address_resolve/AddressResolve_DefaultImpl.cpp:124: CHIP Error 0x00000032: Timeout'], 1);
  assert.deepStrictEqual(h.map(x => [x.key, x.node]), [['unreachable', '3176']]);
});

console.log('\n  ' + pass + ' passed, ' + fail + ' failed');
process.exit(fail ? 1 : 0);
