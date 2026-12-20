#!/usr/bin/env node
// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit test for the page renderers: tab routing (the tab bar, the panels and go()), the bar
// chart (renderBarChart) and the resource history chart (renderChart). The functions are
// EXTRACTED from hub_inspector_ui.html by name and run against a minimal DOM stand-in, so the
// test stays bound to the shipped code. No browser needed.
//
// Run: node apps/HubInspector/tests/test-renderers.js
'use strict';
const fs = require('fs'), os = require('os'), path = require('path'), assert = require('assert');
const src = fs.readFileSync(path.join(__dirname, '..', 'hub_inspector_ui.html'), 'utf8');

function extractFn(name) {
  const start = src.indexOf('function ' + name + '(');
  assert(start >= 0, 'function not found: ' + name);
  // The body starts after the parameter list, which can hold a default such as opts={}.
  const open = src.indexOf('{', src.slice(start).search(/\)\s*\{/) + start);
  let depth = 0, i = open;
  for (; i < src.length; i++) {
    if (src[i] === '{') depth++;
    else if (src[i] === '}') { depth--; if (depth === 0) { i++; break; } }
  }
  return src.slice(start, i);
}
const line = re => { const m = src.match(re); assert(m, 'not found: ' + re); return m[0]; };
const R_SRC = line(/const R=\{[^}]*\};/);
const TABS = [...src.matchAll(/class="tab[^"]*" data-tab="([^"]+)"/g)].map(m => m[1]);
const PANELS = [...src.matchAll(/class="panel[^"]*" id="p-([^"]+)"/g)].map(m => m[1]);
const R_KEYS = [...R_SRC.slice(8).matchAll(/'?([\w-]+)'?:r\w+/g)].map(m => m[1]);

// A DOM stand-in: elements by id, plus the tab and panel lists go() walks.
const harness = `
const calls=[];let curTab='dashboard';const store={};
const localStorage={setItem:(k,v)=>{store[k]=v},getItem:k=>store[k]};
const cls=()=>{const s=new Set();return{toggle:(c,on)=>on?s.add(c):s.delete(c),has:c=>s.has(c)}};
const tabs=${JSON.stringify(TABS)}.map(t=>({dataset:{tab:t},classList:cls()}));
const panels=${JSON.stringify(PANELS)}.map(t=>({id:'p-'+t,classList:cls(),children:[],q:{}, querySelector(sel){return this.q[sel]||null}}));
const els={};
const document={
  querySelectorAll:sel=>sel==='.tab'?tabs:sel==='.panel'?panels:[],
  getElementById:id=>panels.find(p=>p.id===id)||els[id]||null
};
${R_KEYS.map(k => 'function ' + ({ dashboard: 'rDashboard', devices: 'rDevices', apps: 'rApps', code: 'rCode', network: 'rNetwork', health: 'rHealth', performance: 'rPerf', config: 'rConfig', snapshots: 'rSnap', 'radio-capture': 'rRadioCapture' }[k] || 'rX_' + k.replace(/\W/g, '_')) + '(){calls.push(' + JSON.stringify(k) + ');return Promise.resolve()}').join('\n')}
${R_SRC}
${extractFn('go')}
let scale='C';const tScale=()=>scale;
${line(/let TH=\{[^}]*\};/)}
${line(/const chartData=\{\};/)}
${['h', 'tSym', 'c2u', 'renderBarChart', 'renderChart'].map(extractFn).join('\n')}
module.exports={go,tabs,panels,calls,store,els,renderBarChart,renderChart,setScale:s=>{scale=s},getCur:()=>curTab};
`;
const tmp = path.join(os.tmpdir(), 'hd_render_' + process.pid + '.js');
fs.writeFileSync(tmp, harness);
const M = require(tmp);
process.on('exit', () => { try { fs.unlinkSync(tmp); } catch (e) {} });

let pass = 0, fail = 0;
function t(n, fn) { try { fn(); pass++; console.log('  ok   ' + n); }
  catch (e) { fail++; console.log('  FAIL ' + n + '\n         ' + e.message); } }
const el = id => (M.els[id] = { id, innerHTML: '', offsetWidth: 800, querySelector: () => null });

console.log('tab routing');

t('every tab has a renderer and a panel, and every renderer a tab', () => {
  assert(TABS.length >= 10, 'tabs found: ' + TABS.length);
  assert.deepStrictEqual([...TABS].sort(), [...PANELS].sort());
  assert.deepStrictEqual([...TABS].sort(), [...R_KEYS].sort());
});

t('go() marks one tab and its panel active, saves the choice and renders an empty panel', () => {
  M.calls.length = 0;
  M.go('health');
  assert.deepStrictEqual(M.tabs.filter(x => x.classList.has('active')).map(x => x.dataset.tab), ['health']);
  assert.deepStrictEqual(M.panels.filter(x => x.classList.has('active')).map(x => x.id), ['p-health']);
  assert.strictEqual(M.store.hub_diag_tab, 'health');
  assert.deepStrictEqual(M.calls, ['health']);
});

t('go() keeps a rendered panel; renders again one left loading or in error', () => {
  const p = M.panels.find(x => x.id === 'p-apps');
  p.children = [{}]; M.calls.length = 0;
  M.go('apps'); assert.deepStrictEqual(M.calls, []);
  p.q['.loading'] = {}; M.go('apps'); assert.deepStrictEqual(M.calls, ['apps']);
  p.q = { '.err': {} }; M.calls.length = 0; M.go('apps'); assert.deepStrictEqual(M.calls, ['apps']);
  p.children = []; p.q = {};
});

t('an unknown saved tab name opens the dashboard', () => {
  M.calls.length = 0;
  assert.doesNotThrow(() => M.go('no-such-tab'));
  assert.strictEqual(M.getCur(), 'dashboard');
  assert.strictEqual(M.store.hub_diag_tab, 'dashboard');
  assert.deepStrictEqual(M.calls, ['dashboard']);
});

console.log('bar chart');

const bars = html => [...html.matchAll(/width:([\d.]+)%;height:100%/g)].map(m => +m[1]);
const pcts = html => [...html.matchAll(/\(([\d.]+)%\)<\/div>/g)].map(m => +m[1]);

t('the largest value fills the bar; the others in proportion; shares add up', () => {
  el('bc');
  M.renderBarChart([{ label: 'A', value: 50 }, { label: 'B', value: 25 }, { label: 'C', value: 25 }], 'bc');
  assert.deepStrictEqual(bars(M.els.bc.innerHTML), [100, 50, 50]);
  assert.deepStrictEqual(pcts(M.els.bc.innerHTML), [50, 25, 25]);
});

t('labels are escaped; the format option formats values', () => {
  el('bc');
  M.renderBarChart([{ label: '<b>x</b>', value: 2048 }], 'bc', { format: v => (v / 1024) + ' KB' });
  assert(!M.els.bc.innerHTML.includes('<b>x'), 'label not escaped');
  assert(M.els.bc.innerHTML.includes('2 KB (100.0%)'));
});

t('no data or an all-zero total leaves the container alone', () => {
  el('bc'); M.els.bc.innerHTML = 'before';
  M.renderBarChart([], 'bc'); M.renderBarChart(null, 'bc'); M.renderBarChart([{ label: 'A', value: 0 }], 'bc');
  assert.strictEqual(M.els.bc.innerHTML, 'before');
});

console.log('resource history chart');

const pts = (n, f) => Array.from({ length: n }, (_, i) => Object.assign({
  time: (i < n / 2 ? '2026-01-01' : '2026-01-02') + ' ' + String(i % 24).padStart(2, '0') + ':00',
  freeOS: 300000 + i * 1000, freeJava: 200000, cpuLoad: 1 + i / 10, tempC: 40 + i / 10
}, f ? f(i) : {}));
const points = (html, n) => html.match(/<polyline points="([^"]*)"/g).map(s => s.slice(18, -1).split(' ').length);

t('one point per sample on each line; no NaN or undefined anywhere', () => {
  el('ch');
  M.renderChart(pts(12), 'ch');
  const html = M.els.ch.innerHTML;
  assert.deepStrictEqual(points(html), [12, 12, 12]);
  assert(!/NaN|undefined|Infinity/.test(html), 'bad number in the SVG');
  assert(/12 samples &mdash; 2026-01-01 00:00 to 2026-01-02 11:00/.test(html));
});

t('a day change draws a divider', () => {
  el('ch'); M.renderChart(pts(12), 'ch');
  assert.strictEqual((M.els.ch.innerHTML.match(/stroke-dasharray="4"/g) || []).length, 1);
});

t('missing temperatures break the line; none at all drops the temperature axis', () => {
  el('ch');
  M.renderChart(pts(10, i => (i === 4 || i === 5 ? { tempC: null } : {})), 'ch');
  const d = M.els.ch.innerHTML.match(/<path d="([^"]*)"/)[1];
  assert.strictEqual((d.match(/M/g) || []).length, 2, d);
  assert.strictEqual((d.match(/[ML]/g) || []).length, 8);
  el('ch');
  M.renderChart(pts(10, () => ({ tempC: null })), 'ch');
  assert(!/<path d=|Hub temp/.test(M.els.ch.innerHTML));
  assert(!/NaN/.test(M.els.ch.innerHTML));
});

t('Fahrenheit hubs label the temperature axis in °F', () => {
  M.setScale('F');
  try { el('ch'); M.renderChart(pts(6), 'ch'); assert(M.els.ch.innerHTML.includes('Hub temp (°F)')); }
  finally { M.setScale('C'); }
});

t('a zoom range draws only its samples and offers a reset', () => {
  el('ch');
  M.renderChart(pts(20), 'ch', { start: 5, end: 9 });
  assert.deepStrictEqual(points(M.els.ch.innerHTML), [5, 5, 5]);
  assert(/5 of 20 samples/.test(M.els.ch.innerHTML) && /Reset Zoom/.test(M.els.ch.innerHTML));
});

t('fewer than two samples draws nothing', () => {
  el('ch'); M.els.ch.innerHTML = 'before';
  M.renderChart(pts(1), 'ch'); M.renderChart([], 'ch');
  assert.strictEqual(M.els.ch.innerHTML, 'before');
});

t('a constant series stays inside the plot', () => {
  el('ch');
  M.renderChart(pts(5, () => ({ freeOS: 0, freeJava: 0, cpuLoad: 0, tempC: 50 })), 'ch');
  const html = M.els.ch.innerHTML;
  assert(!/NaN|Infinity/.test(html));
  const ys = html.match(/<polyline points="([^"]*)"/g).flatMap(s => s.slice(18, -1).split(' ').map(p => +p.split(',')[1]));
  ys.forEach(y => assert(y >= 30 && y <= 230, 'y outside the plot: ' + y));
});

console.log(`\n${pass}/${pass + fail} passed${fail ? `, ${fail} failed` : ''}`);
process.exit(fail ? 1 : 0);
