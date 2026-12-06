// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Core unit tests for HVAC Scheduler. Parses the block between the
// "Core (pure)" and "End core" markers of the shipped program file and runs it,
// so the tests bind to shipped code. Run under the pinned Groovy 2.4.21 jar:
//   java -cp groovy-all-2.4.21.jar groovy.ui.GroovyMain <this file>

File here = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
String src = new File(here.parentFile, 'HvacSchedulerProgram.groovy').text
int a = src.indexOf('// ── Core (pure)'), b = src.indexOf('// ── End core')
if (a < 0 || b < a) { println '[FAIL] core markers not found'; System.exit(2) }
core = new GroovyShell().parse('import groovy.transform.CompileStatic; ' + src.substring(a, b))   // the core's @CompileStatic needs the file's import; same line keeps line numbers

passed = 0; failed = 0   // binding variables: script methods can't see typed locals; every shared fixture below is untyped for the same reason
void check(String name, Object got, Object want) {
    if (got == want || (got instanceof Number && want instanceof Number && (got as BigDecimal) == (want as BigDecimal))) {
        passed++; println "[PASS] ${name}"
    } else { failed++; println "[FAIL] ${name}: expected ${want}, got ${got}" }
}
TZ = TimeZone.getTimeZone('America/Toronto')

// ── date helpers ──
check('isoDow Saturday', core.isoDow('2026-10-03', TZ), 6)
check('isoDow Monday', core.isoDow('2026-10-05', TZ), 1)
check('addDays across month', core.addDays('2026-10-31', 1, TZ), '2026-11-01')
check('addDays back across DST', core.addDays('2026-11-02', -1, TZ), '2026-11-01')
check('atLocal round trip', core.hhmmOf(core.atLocal('2026-10-03', '06:30', TZ), TZ), '06:30')
check('spring-forward gap moves 02:30 to 03:30', core.hhmmOf(core.atLocal('2026-03-08', '02:30', TZ), TZ), '03:30')
check('fall-back 01:30 exists once', core.hhmmOf(core.atLocal('2026-11-01', '01:30', TZ), TZ), '01:30')
check('numOrNull string', core.numOrNull('18'), 18)
check('numOrNull blank', core.numOrNull(''), null)

// ── transitions ──
long T(String iso, String hhmm) { core.atLocal(iso, hhmm, TZ) }
normal = [name: 'Normal', type: 'time', groups: [
  [name: 'Weekdays', days: [1, 2, 3, 4, 5], periods: [
    [name: 'Wake', start: [kind: 'time', at: '06:30'], profile: 'Home'],
    [name: 'Leave', start: [kind: 'time', at: '08:15'], profile: 'Out'],
    [name: 'Night', start: [kind: 'time', at: '22:00'], profile: 'Sleep']]],
  [name: 'Weekend', days: [6, 7], periods: [
    [name: 'Wake', start: [kind: 'sunrise', offset: -30], profile: 'Home'],
    [name: 'Night', start: [kind: 'var', name: 'nightTime'], profile: 'Sleep']]]]]
Map sunFor(String iso) { [(iso): [rise: T(iso, '07:02'), set: T(iso, '18:30')]] }
Map ctxAt(String iso, String hhmm, Map extra = [:]) {
  Map sun = [:]; [-1, 0, 1].each { sun += sunFor(core.addDays(iso, it, TZ)) }
  [now: T(iso, hhmm), tz: TZ, modeId: 1L, sun: sun, vars: [nightTime: T('2026-01-01', '23:00')]] + extra
}
// A sun-based period more than a day back must still be found: Sunday noon, empty weekend group,
// the Friday evening period starts at sunset. ctx.sun is built the way buildCtx builds it.
sunEve = [name: 'SunEve', type: 'time', groups: [
  [name: 'Weekdays', days: [1, 2, 3, 4, 5], periods: [
    [name: 'Wake', start: [kind: 'time', at: '06:30'], profile: 'Home'],
    [name: 'Eve', start: [kind: 'sunset', offset: 0], profile: 'Sleep']]],
  [name: 'Weekend', days: [6, 7], periods: []]]]
sunSpan = core.metaClass.respondsTo(core, 'sunDates') ? core.sunDates('2026-10-04', TZ) : (-1..1).collect { core.addDays('2026-10-04', it, TZ) }
sunWide = [:]; sunSpan.each { sunWide += sunFor(it) }
check('sun period two days back is current on Sunday', core.currentTransition(sunEve, [now: T('2026-10-04', '12:00'), tz: TZ, modeId: 1L, sun: sunWide, vars: [:]]).period, 'Eve')
sunSpan = core.metaClass.respondsTo(core, 'sunDates') ? core.sunDates('2026-10-05', TZ) : (-1..1).collect { core.addDays('2026-10-05', it, TZ) }
sunWide = [:]; sunSpan.each { sunWide += sunFor(it) }
check('sun period three days back is current on Monday before Wake', core.currentTransition(sunEve, [now: T('2026-10-05', '05:00'), tz: TZ, modeId: 1L, sun: sunWide, vars: [:]]).period, 'Eve')
check('weekday current', core.currentTransition(normal, ctxAt('2026-10-05', '09:00')).period, 'Leave')
check('weekday next', core.nextTransitionOf(normal, ctxAt('2026-10-05', '09:00')).period, 'Night')
check('exact start is current', core.currentTransition(normal, ctxAt('2026-10-05', '06:30')).period, 'Wake')
check('before first period uses previous day', core.currentTransition(normal, ctxAt('2026-10-06', '05:00')).key, '2026-10-05|Weekdays|Night')
check('sunrise offset', core.transitionsForDay(normal, '2026-10-03', ctxAt('2026-10-03', '12:00'))[0].at, T('2026-10-03', '06:32'))
check('var time of day used', core.transitionsForDay(normal, '2026-10-03', ctxAt('2026-10-03', '12:00'))[1].at, T('2026-10-03', '23:00'))
check('missing var skips period', core.transitionsForDay(normal, '2026-10-03', ctxAt('2026-10-03', '12:00', [vars: [:]])).size(), 1)
check('Friday night to Saturday wake', core.nextTransitionOf(normal, ctxAt('2026-10-09', '23:00')).key, '2026-10-10|Weekend|Wake')
dst = [name: 'D', type: 'time', groups: [[name: 'All', days: [1,2,3,4,5,6,7], periods: [
  [name: 'Early', start: [kind: 'time', at: '02:30'], profile: 'Home']]]]]
check('DST gap period still fires once', core.transitionsForDay(dst, '2026-03-08', ctxAt('2026-03-08', '12:00')).size(), 1)
check('DST gap period lands at 03:30', core.transitionsForDay(dst, '2026-03-08', ctxAt('2026-03-08', '12:00'))[0].at, T('2026-03-08', '03:30'))
check('DST gap: before it, previous day is current', core.currentTransition(dst, ctxAt('2026-03-08', '03:10')).key, '2026-03-07|All|Early')
dst2 = [name: 'D2', type: 'time', groups: [[name: 'All', days: [1,2,3,4,5,6,7], periods: [
  [name: 'Rep', start: [kind: 'time', at: '01:30'], profile: 'Home']]]]]
check('DST repeat period fires once', core.transitionsForDay(dst2, '2026-11-01', ctxAt('2026-11-01', '12:00')).size(), 1)
repAt = core.transitionsForDay(dst2, '2026-11-01', ctxAt('2026-11-01', '12:00'))[0].at as long
check('DST repeat does not fire twice', core.nextTransitionOf(dst2, ctxAt('2026-11-01', '12:00') + [now: repAt + 3600000L]).key, '2026-11-02|All|Rep')
check('no group for day gives none', core.transitionsForDay([name: 'X', type: 'time', groups: []], '2026-10-05', ctxAt('2026-10-05', '12:00')), [])

// ── resolver ──
cfgBase = [profiles: [
    [name: 'Home', heat: 21.0, cool: 24.0, fan: 'auto'], [name: 'Out', heat: 19.0, cool: 27.0],
    [name: 'Sleep', heat: 18.0, cool: 26.0], [name: 'Away', heat: 16.0, cool: 29.0],
    [name: 'Var', heatVar: 'comfort']],
  schedules: [normal, [name: 'Cottage', type: 'mode', rows: [[modes: [1, 2], profile: 'Home'], [modes: [3], profile: 'Sleep']]]],
  active: 'Normal', overrides: [[modeId: 4, profile: 'Away']],
  eco: [offset: 2.0, onOverrides: true], options: [separation: 2.0]]
rt0 = [paused: false, eco: false, hold: null]
at9 = ctxAt('2026-10-05', '09:00')
Map r(Map cfg = cfgBase, Map rt = rt0, Map ctx = at9) { core.resolveTarget(cfg, rt, ctx) }

check('schedule layer', r().layer, 'schedule')
check('schedule profile', r().profile, 'Out')
check('paused wins', r(cfgBase, rt0 + [paused: true]).layer, 'paused')
check('restricted pauses', r(cfgBase, rt0, at9 + [restricted: true]).layer, 'paused')
check('hold beats override', r(cfgBase, rt0 + [hold: [kind: 'profile', profile: 'Sleep', end: 'indefinite']], at9 + [modeId: 4L]).profile, 'Sleep')
check('override beats schedule', r(cfgBase, rt0, at9 + [modeId: 4L]).profile, 'Away')
check('override matched by id', r(cfgBase, rt0, at9 + [modeId: 4L]).overrideModeId, 4L)
check('eco lowers heat', r(cfgBase, rt0 + [eco: true]).heat, 17.0)
check('eco raises cool', r(cfgBase, rt0 + [eco: true]).cool, 29.0)
check('eco on override by default', r(cfgBase, rt0 + [eco: true], at9 + [modeId: 4L]).heat, 14.0)
check('eco off override when disabled', r(cfgBase + [eco: [offset: 2.0, onOverrides: false]], rt0 + [eco: true], at9 + [modeId: 4L]).heat, 16.0)
check('eco offset change does not stack', r(cfgBase + [eco: [offset: 3.0, onOverrides: true]], rt0 + [eco: true]).heat, 16.0)
check('eco off during override returns override value', r(cfgBase, rt0, at9 + [modeId: 4L]).heat, 16.0)
check('eco switch lowers heat', r(cfgBase, rt0, at9 + [ecoSwitch: true]).heat, 17.0)
check('eco switch marks the target', r(cfgBase, rt0, at9 + [ecoSwitch: true]).eco, true)
check('eco switch and manual eco do not stack', r(cfgBase, rt0 + [eco: true], at9 + [ecoSwitch: true]).heat, 17.0)
check('eco switch on override by default', r(cfgBase, rt0, at9 + [modeId: 4L, ecoSwitch: true]).heat, 14.0)
check('eco switch off override when disabled', r(cfgBase + [eco: [offset: 2.0, onOverrides: false]], rt0, at9 + [modeId: 4L, ecoSwitch: true]).heat, 16.0)
check('eco switch on a hold', r(cfgBase, rt0 + [hold: [kind: 'setpoints', heat: 23.0, end: 'next']], at9 + [ecoSwitch: true]).heat, 21.0)
check('eco switch while paused stays paused', r(cfgBase, rt0 + [paused: true], at9 + [ecoSwitch: true]).layer, 'paused')
check('eco switch clear, manual off: no eco', r(cfgBase, rt0, at9 + [ecoSwitch: false]).eco, false)
check('mode schedule row', r(cfgBase + [active: 'Cottage'], rt0, at9 + [modeId: 3L]).profile, 'Sleep')
check('mode schedule unlisted mode', r(cfgBase + [active: 'Cottage'], rt0, at9 + [modeId: 5L]).layer, 'none')
check('mode schedule key is the mode', r(cfgBase + [active: 'Cottage'], rt0, at9 + [modeId: 3L]).transitionKey, 'mode|3')
check('variable setpoint', core.profileValues(cfgBase, 'Var', at9 + [vars: [comfort: 22.5]]).heat, 22.5)
check('missing profile resolves to none', r(cfgBase + [overrides: [[modeId: 4, profile: 'Gone']]], rt0, at9 + [modeId: 4L]).layer, 'none')
check('setpoint hold', r(cfgBase, rt0 + [hold: [kind: 'setpoints', heat: 23.0, end: 'next']]).heat, 23.0)
// hold expiry
tgt = r()
check('next hold lives within period', core.holdExpired([end: 'next', transitionKey: tgt.transitionKey, overrideModeId: null], tgt, at9.now as long), false)
check('next hold ends at transition', core.holdExpired([end: 'next', transitionKey: 'old', overrideModeId: null], tgt, at9.now as long), true)
check('next hold ends when override starts', core.holdExpired([end: 'next', transitionKey: tgt.transitionKey, overrideModeId: null], r(cfgBase, rt0, at9 + [modeId: 4L]), at9.now as long), true)
check('timed hold before end', core.holdExpired([end: 'at', until: (at9.now as long) + 1000], tgt, at9.now as long), false)
check('timed hold after end', core.holdExpired([end: 'at', until: (at9.now as long) - 1], tgt, at9.now as long), true)
check('indefinite hold', core.holdExpired([end: 'indefinite'], tgt, at9.now as long), false)
pausedTgt = r(cfgBase, rt0 + [paused: true])
check('next hold survives pause', core.holdExpired([end: 'next', transitionKey: tgt.transitionKey, overrideModeId: null], pausedTgt, at9.now as long), false)
restrictedTgt = r(cfgBase, rt0, at9 + [restricted: true])
check('next hold survives restriction', core.holdExpired([end: 'next', transitionKey: tgt.transitionKey, overrideModeId: null], restrictedTgt, at9.now as long), false)

// ── planWrites ──
Map th(String mode, Object heat = 20.0, Object cool = 25.0, String fan = 'auto') { [id: '1', mode: mode, heat: heat, cool: cool, fan: fan] }
List cmds(Map t, Map th, Map o = [separation: 2.0]) { core.planWrites(t, [th], o).collect { "${it.command}=${it.value}".toString() } }
tg = [layer: 'schedule', heat: 21.0, cool: 24.0]
check('heat mode writes heat only', cmds(tg, th('heat')), ['setHeatingSetpoint=21.0'])
check('cool mode writes cool only', cmds(tg, th('cool')), ['setCoolingSetpoint=24.0'])
check('off writes nothing', cmds(tg, th('off')), [])
check('equal value not written', cmds([layer: 'schedule', heat: 20.0], th('heat')), [])
check('force rewrites equal value', cmds([layer: 'schedule', heat: 20.0], th('heat'), [separation: 2.0, force: true]), ['setHeatingSetpoint=20.0'])
check('auto both, separation raises cool', cmds([layer: 'schedule', heat: 23.0, cool: 24.0], th('auto', 20.0, 24.0)), ['setHeatingSetpoint=23.0', 'setCoolingSetpoint=25.0'])
check('auto heat only, lowered under current cool', cmds([layer: 'schedule', heat: 24.0], th('auto', 20.0, 25.0)), ['setHeatingSetpoint=23.0'])
check('auto cool only, raised over current heat', cmds([layer: 'schedule', cool: 21.0], th('auto', 20.0, 25.0)), ['setCoolingSetpoint=22.0'])
check('mode change then setpoint for new mode', cmds([layer: 'schedule', heat: 21.0, cool: 24.0, mode: 'cool'], th('heat')), ['setThermostatMode=cool', 'setCoolingSetpoint=24.0'])
check('fan written when different', cmds([layer: 'schedule', fan: 'on'], th('heat')), ['setThermostatFanMode=on'])
check('paused writes nothing', cmds([layer: 'paused'], th('heat')), [])
check('blank values leave thermostat alone', cmds([layer: 'schedule'], th('heat')), [])
pair = [th('off') + [id: '1'], th('off') + [id: '2']]
nm = core.planWrites([layer: 'schedule', heat: 21.0, mode: 'heat'], pair, [separation: 2.0, noModeIds: ['1']])
check('noModeIds: listed off thermostat gets no writes', nm.findAll { it.id == '1' }, [])
check('noModeIds: unlisted thermostat gets mode then setpoint', nm.findAll { it.id == '2' }.collect { "${it.command}=${it.value}".toString() }, ['setThermostatMode=heat', 'setHeatingSetpoint=21.0'])

// ── restrictions and wake ──
check('no restrictions', core.restrictedNow(null, at9), false)
check('day restriction', core.restrictedNow([days: [6, 7]], at9), true)
check('mode restriction', core.restrictedNow([modeIds: [2]], at9), true)
check('inside time window', core.restrictedNow([from: [kind: 'time', at: '08:00'], to: [kind: 'time', at: '17:00']], at9), false)
check('outside time window', core.restrictedNow([from: [kind: 'time', at: '10:00'], to: [kind: 'time', at: '17:00']], at9), true)
check('overnight window', core.restrictedNow([from: [kind: 'time', at: '22:00'], to: [kind: 'time', at: '06:00']], ctxAt('2026-10-05', '23:00')), false)
check('wake at next transition', core.nextWake(cfgBase, rt0, at9), T('2026-10-05', '22:00'))
check('wake at hold end when sooner', core.nextWake(cfgBase, rt0 + [hold: [end: 'at', until: T('2026-10-05', '10:00')]], at9), T('2026-10-05', '10:00'))
check('wake at midnight at the latest', core.nextWake(cfgBase + [active: 'Cottage'], rt0, at9), T('2026-10-06', '00:00'))
check('nextWake never in the past', core.nextWake(cfgBase, rt0 + [hold: [end: 'at', until: (at9.now as long) - 60000]], at9) > (at9.now as long), true)

// ── validation and commands ──
env = [scale: 'C', vars: ['comfort', 'nightTime'], modeIds: [1L, 2L, 3L, 4L]]
check('default config is valid', core.validateConfig(core.defaultConfig('C'), env), [])
check('default config is valid on a Fahrenheit hub', core.validateConfig(core.defaultConfig('F'), env + [scale: 'F']), [])
check('default config is valid on a Fahrenheit hub, seeded', core.validateConfig(core.seedOverrides(core.defaultConfig('F'), [[id: 4L, name: 'Away']]), env + [scale: 'F']), [])
check('cfgBase is valid', core.validateConfig(cfgBase + [v: 1], env), [])
check('unknown profile', core.validateConfig(cfgBase + [overrides: [[modeId: 4, profile: 'Gone']]], env).size(), 1)
check('duplicate profile names', core.validateConfig(cfgBase + [profiles: cfgBase.profiles + [[name: 'Home', heat: 20.0]]], env).size(), 1)
check('day in two groups', core.validateConfig(cfgBase + [schedules: [[name: 'N', type: 'time', groups: [[name: 'A', days: [1,2,3,4,5,6,7], periods: []], [name: 'B', days: [1], periods: []]]]], active: 'N'], env).isEmpty(), false)
check('day in no group', core.validateConfig(cfgBase + [schedules: [[name: 'N', type: 'time', groups: [[name: 'A', days: [1], periods: []]]]], active: 'N'], env).isEmpty(), false)
check('same time twice in a group', core.validateConfig(cfgBase + [schedules: [[name: 'N', type: 'time', groups: [[name: 'A', days: [1,2,3,4,5,6,7], periods: [
    [name: 'X', start: [kind: 'time', at: '06:00'], profile: 'Home'], [name: 'Y', start: [kind: 'time', at: '06:00'], profile: 'Home']]]]]], active: 'N'], env).isEmpty(), false)
check('out of range setpoint', core.validateConfig(cfgBase + [profiles: cfgBase.profiles + [[name: 'Hot', heat: 60.0]]], env).size(), 1)
fenv = env + [scale: 'F']
fProfiles = [[name: 'Home', heat: 70.0, cool: 75.0], [name: 'Sleep', heat: 65.0, cool: 78.0]]
check('F heat 31 rejected', core.validateConfig(core.defaultConfig('F') + [profiles: fProfiles + [[name: 'F1', heat: 31.0]]], fenv).size(), 1)
check('F heat 32 accepted', core.validateConfig(core.defaultConfig('F') + [profiles: fProfiles + [[name: 'F2', heat: 32.0]]], fenv), [])
check('F heat 104 accepted', core.validateConfig(core.defaultConfig('F') + [profiles: fProfiles + [[name: 'F3', heat: 104.0]]], fenv), [])
check('unknown variable', core.validateConfig(cfgBase + [profiles: cfgBase.profiles + [[name: 'V', heatVar: 'nope']]], env).size(), 1)
check('unknown active schedule', core.validateConfig(cfgBase + [active: 'Nope'], env).isEmpty(), false)
check('end default next', core.parseEnd(null).end, 'next')
check('end minutes from string', core.parseEnd('30').minutes, 30)
check('end iso', core.parseEnd('2026-10-05T22:00:00-04:00').end, 'at')
check('huge minutes is an error not a throw', core.parseCommand([command: 'holdProfile', profile: 'Sleep', end: '99999999999']).ok, false)
check('end garbage', core.parseEnd('soon').error != null, true)
check('hold profile', core.parseCommand([command: 'holdProfile', profile: 'Sleep', end: '']).args.end, 'next')
check('hold profile needs profile', core.parseCommand([command: 'holdProfile']).ok, false)
check('hold setpoints from strings', core.parseCommand([command: 'holdSetpoints', heating: '18', end: 'indefinite']).args.heat, 18)
check('hold setpoints needs a value', core.parseCommand([command: 'holdSetpoints', heating: '', cooling: '']).ok, false)
check('setEco needs on or off', core.parseCommand([command: 'setEco', state: 'maybe']).ok, false)
check('setEcoOffset from string', core.parseCommand([command: 'setEcoOffset', offset: '2.5']).args.offset, 2.5)
check('setSchedule needs name', core.parseCommand([command: 'setSchedule', schedule: '']).ok, false)
check('unknown command', core.parseCommand([command: 'explode']).ok, false)
['on', 'off', 'resume', 'applyNow', 'advance', 'refresh'].each { check("bare ${it}", core.parseCommand([command: it]).ok, true) }

// ── write check outcome ──
wbatch = [[id: '1', command: 'setHeatingSetpoint', value: 18.0], [id: '1', command: 'setCoolingSetpoint', value: 26.0],
          [id: '2', command: 'setHeatingSetpoint', value: 18.0]]
check('every thermostat confirmed is ok', core.applyOutcome(wbatch, ['1', '2']), 'ok')
check('some thermostats confirmed is partial', core.applyOutcome(wbatch, ['2']), 'partial')
check('no thermostat confirmed is failed', core.applyOutcome(wbatch, []), 'failed')
check('confirmed ids outside the batch do not count', core.applyOutcome(wbatch, ['3']), 'failed')
check('empty batch is ok', core.applyOutcome([], []), 'ok')

// ── new program seeding ──
seedModes = [[id: 1L, name: 'Day'], [id: 4L, name: 'Away']]
check('new program maps Away mode to Away profile', core.seedOverrides(core.defaultConfig('C'), seedModes).overrides, [[modeId: 4L, profile: 'Away']])
check('Away matched by name, any case', core.seedOverrides(core.defaultConfig('C'), [[id: 7L, name: 'away']]).overrides, [[modeId: 7L, profile: 'Away']])
check('no Away mode leaves overrides empty', core.seedOverrides(core.defaultConfig('C'), [[id: 1L, name: 'Day']]).overrides, [])
check('no Away profile leaves overrides empty', core.seedOverrides(core.defaultConfig('C') + [profiles: [[name: 'Home', heat: 21.0]]], seedModes).overrides, [])
check('existing overrides are kept', core.seedOverrides(core.defaultConfig('C') + [overrides: [[modeId: 1L, profile: 'Home']]], seedModes).overrides, [[modeId: 1L, profile: 'Home']])
check('seeded default config validates', core.validateConfig(core.seedOverrides(core.defaultConfig('C'), seedModes), [scale: 'C', vars: [], modeIds: [1L, 4L]]), [])

// ── overdue wake ──
check('no recorded wake is not overdue', core.wakeOverdue(null, 1000000L), false)
check('wake 5 min late is not overdue', core.wakeOverdue(700000L, 1000000L), false)
check('wake over 5 min late is overdue', core.wakeOverdue(699000L, 1000000L), true)
check('future wake is not overdue', core.wakeOverdue(2000000L, 1000000L), false)

// ── overdue write check ──
check('no pending check is not overdue', core.verifyOverdue(null, 100000L), false)
check('check 30 s old is not overdue', core.verifyOverdue([writes: [], at: 70000L], 100000L), false)
check('check 60 s old is not overdue', core.verifyOverdue([writes: [], at: 40000L], 100000L), false)
check('check 61 s old is overdue', core.verifyOverdue([writes: [], at: 39000L], 100000L), true)
check('check without a time is overdue', core.verifyOverdue([writes: []], 100000L), true)

check('check 61 s after the first write but 20 s after the latest is not overdue', core.verifyOverdue([writes: [], at: 39000L, last: 80000L], 100000L), false)
check('check 61 s after the latest write is overdue', core.verifyOverdue([writes: [], at: 10000L, last: 39000L], 100000L), true)

// ── merged write checks ──
pend = [[id: '1', command: 'setHeatingSetpoint', value: 21.0], [id: '2', command: 'setHeatingSetpoint', value: 21.0]]
mrg = core.mergeWrites(pend, [[id: '2', command: 'setHeatingSetpoint', value: 18.0], [id: '2', command: 'setCoolingSetpoint', value: 26.0]])
check('merge keeps writes the new batch does not touch', mrg.findAll { it.id == '1' }.size(), 1)
check('merge replaces the same thermostat and command', mrg.findAll { it.id == '2' && it.command == 'setHeatingSetpoint' }*.value, [18.0])
check('merge adds new commands', mrg.size(), 3)
check('merge into nothing is the batch', core.mergeWrites(null, pend), pend)
check('merged batch with an unconfirmed earlier write is partial', core.applyOutcome(mrg, ['2']), 'partial')

// ── hub variable rename ──
vcfg = [profiles: [[name: 'V', heatVar: 'comfort', coolVar: 'comfort'], [name: 'H', heat: 20.0]],
        schedules: [[name: 'N', type: 'time', groups: [[name: 'A', days: [1,2,3,4,5,6,7], periods: [
            [name: 'Night', start: [kind: 'var', name: 'comfort'], profile: 'H'],
            [name: 'Day', start: [kind: 'time', at: '06:00'], profile: 'H']]]]]]]
check('rename reports a change', core.renameVarRefs(vcfg, 'comfort', 'cosy'), true)
check('rename rewrites profile variables', [vcfg.profiles[0].heatVar, vcfg.profiles[0].coolVar], ['cosy', 'cosy'])
check('rename rewrites period starts', vcfg.schedules[0].groups[0].periods[0].start.name, 'cosy')
check('rename leaves other periods alone', vcfg.schedules[0].groups[0].periods[1].start, [kind: 'time', at: '06:00'])
check('rename of an unused variable changes nothing', core.renameVarRefs(vcfg, 'other', 'x'), false)
check('rename on an empty config changes nothing', core.renameVarRefs([:], 'a', 'b'), false)

// ── hold setpoint range ──
check('hold setpoints in range (C)', core.setpointRangeError(21.0, 24.0, 'C'), null)
check('hold heating over 40 C', core.setpointRangeError(41.0, null, 'C') != null, true)
check('hold cooling under 0 C', core.setpointRangeError(null, -1.0, 'C') != null, true)
check('hold 70 F in range', core.setpointRangeError(70.0, 75.0, 'F'), null)
check('hold 31 F out of range', core.setpointRangeError(31.0, null, 'F') != null, true)
check('hold 104 F in range', core.setpointRangeError(null, 104.0, 'F'), null)
check('hold 70 is out of range in C', core.setpointRangeError(70.0, null, 'C') != null, true)

// ── fan writes and off thermostats ──
check('no fan write to an off thermostat', cmds([layer: 'schedule', fan: 'on'], th('off')), [])
check('no fan write when the target turns the thermostat off', cmds([layer: 'schedule', fan: 'on', mode: 'off'], th('heat')), ['setThermostatMode=off'])
check('fan write when the target turns an off thermostat on', cmds([layer: 'schedule', fan: 'on', mode: 'heat'], th('off')), ['setThermostatMode=heat', 'setThermostatFanMode=on'])
check('no fan write to an off thermostat kept off by noModeIds', core.planWrites([layer: 'schedule', fan: 'on', mode: 'heat'], [th('off')], [separation: 2.0, noModeIds: ['1']]), [])

// ── strict end parsing ──
check('ISO with trailing junk is an error', core.parseEnd('2026-10-05T22:00:00-04:00junk').error != null, true)
check('ISO minutes form with trailing junk is an error', core.parseEnd('2026-10-05T22:00-04:00x').error != null, true)
check('ISO minutes form parses', core.parseEnd('2026-10-05T22:00-04:00').end, 'at')
isoNow = core.parseEnd('2026-10-05T22:00:00-04:00').until as long
check('ISO time in the past is an error', core.parseEnd('2026-10-05T22:00:00-04:00', isoNow + 1000L).error != null, true)
check('ISO time now is an error', core.parseEnd('2026-10-05T22:00:00-04:00', isoNow).error != null, true)
check('ISO time in the future is accepted', core.parseEnd('2026-10-05T22:00:00-04:00', isoNow - 1000L).end, 'at')
check('past ISO end makes the command fail', core.parseCommand([command: 'holdProfile', profile: 'Sleep', end: '2026-10-05T22:00:00-04:00'], isoNow + 1000L).ok, false)

// ── PUT ──
envC = [scale: 'C', vars: ['comfort'], modeIds: [1L, 2L, 3L, 4L]]
check('revision is stable', core.revisionOf(cfgBase), core.revisionOf(core.parseJsonLike(cfgBase)))
check('revision changes with a value', core.revisionOf(cfgBase) != core.revisionOf(cfgBase + [active: 'Cottage']), true)
check('shape: complete document passes', core.putShapeErrors([profiles: [], schedules: [], active: 'N', overrides: []]), [])
check('shape: missing profiles', core.putShapeErrors([schedules: [], active: 'N', overrides: []]), ['config.profiles must be a list'])
check('shape: active must be text', core.putShapeErrors([profiles: [], schedules: [], active: 3, overrides: []]), ['config.active must be text'])
check('shape: overrides may be absent', core.putShapeErrors([profiles: [], schedules: [], active: 'N']), [])
check('document keeps only document fields', core.putDocument(cfgBase).keySet() as List, ['v', 'profiles', 'schedules', 'active', 'overrides'])
check('document defaults overrides', core.putDocument([profiles: [], schedules: [], active: 'N']).overrides, [])
check('options: none present is valid', core.validateOptions([:], envC), [])
check('options: eco offset range', core.validateOptions([eco: [offset: 11]], envC), ['eco.offset must be a number from -10 to 10'])
check('options: whilePaused value', core.validateOptions([options: [whilePaused: 'bogus']], envC), ['options.whilePaused must be leave or off'])
check('options: onResume value', core.validateOptions([options: [onResume: 'x']], envC), ['options.onResume must be restore or leaveOff'])
check('options: separation range', core.validateOptions([options: [separation: -1]], envC), ['options.separation must be a number from 0 to 10'])
check('options: day out of range', core.validateOptions([restrictions: [days: [0]]], envC), ['restrictions.days must hold days 1 to 7'])
check('options: unknown mode', core.validateOptions([restrictions: [modeIds: [99]]], envC), ['restrictions.modeIds: unknown mode 99'])
check('options: bad window start', core.validateOptions([restrictions: [from: [kind: 'time', at: '25:00']]], envC), ['restrictions.from is not a valid start'])
check('options: sunset window start', core.validateOptions([restrictions: [from: [kind: 'sunset', offset: -15]]], envC), [])
check('settings: eco group', core.optionSettings([eco: [offset: 3, onOverrides: false]]),
      [[name: 'ecoOffset', type: 'decimal', value: 3], [name: 'ecoOnOverrides', type: 'bool', value: false]])
check('settings: absent groups write nothing', core.optionSettings([:]), [])
check('settings: window cleared', core.optionSettings([restrictions: [from: null]]).findAll { it.name.startsWith('restrictFrom') },
      [[name: 'restrictFrom', type: 'enum', value: 'any'], [name: 'restrictFromAt', type: 'time', value: null], [name: 'restrictFromOffset', type: 'number', value: null]])
check('settings: window at a time', core.optionSettings([restrictions: [to: [kind: 'time', at: '07:15']]]).findAll { it.name.startsWith('restrictTo') },
      [[name: 'restrictTo', type: 'enum', value: 'time'], [name: 'restrictToAt', type: 'time', value: '07:15'], [name: 'restrictToOffset', type: 'number', value: null]])
check('settings: days and modes as text', core.optionSettings([restrictions: [days: [1, 7], modeIds: [4]]]).findAll { it.name in ['restrictDays', 'restrictModes'] },
      [[name: 'restrictDays', type: 'enum', value: ['1', '7']], [name: 'restrictModes', type: 'mode', value: ['4']]])

// ── built-in import ──
bModes = [[id: 1L, name: 'Day'], [id: 2L, name: 'Evening'], [id: 3L, name: 'Night'], [id: 4L, name: 'Away']]
bEnv = [scale: 'C', vars: ['comfort'], modeIds: [1L, 2L, 3L, 4L]]
bSettings = [origLabel: 'Thermostat Scheduler: Living', schedTypeL: 'Time Periods', therm: ['11': 'Th A', '12': 'Th B'],
    disabled: ['21': 'Peak'], disabledOff: 'true', turnThermOff: 'true', setOnStart: 'false',
    'timeWake.1': 'A specific time', 'atTimeWake.1': '06:30', 'timeNight.1': 'Sunset', 'atSunsetOffsetNight.1': '-30',
    'timeWake.2': 'Sunrise', 'atSunriseOffsetWake.2': '', 'timeNight.2': 'A specific time', 'atTimeNight.2': '2026-01-01T23:00:00.000-0500',
    'timeLeave.1': 'A specific time', 'atTimeLeave.1': '09:00',           // Leave is not in timeSort: leftover
    'timeWake.3': 'A specific time', 'atTimeWake.3': '05:00']            // group 3 is not in dayGroups: leftover
bState = [timeSort: ['Wake', 'Night'], dayGroups: ['1': [true, true, true, true, true, false, false], '2': [false, false, false, false, false, true, true]],
    dayGroupsList: ['1': 'Mon-Tue-Wed-Thu-Fri', '2': 'Sat-Sun'],
    'heatWake.1': 21.0, 'modWake.1': 'Heat', 'fanWake.1': 'Auto', 'heatNight.1': 18.0,
    'heatWake.2': 22.0, 'heatNight.2': 18.0,
    'heatLeave.1': 15.0, 'heatWake.3': 30.0,
    heatAway: 16.0, ecoSet: 4.0, inEcoMode: true]
bc = core.convertBuiltin(bSettings, bState, bModes)
bs = bc.doc.schedules[0]
check('import: no errors', bc.errors, [])
check('import: result validates', core.validateConfig(bc.doc, bEnv), [])
check('import: options validate', core.validateOptions(bc.options, bEnv), [])
check('import: time schedule', [bs.type, bc.doc.active], ['time', bs.name])
check('import: day groups', bs.groups.collect { [it.name, it.days] }, [['Mon-Tue-Wed-Thu-Fri', [1, 2, 3, 4, 5]], ['Sat-Sun', [6, 7]]])
check('leftover period and group keys ignored', bs.groups.collect { it.periods*.name }, [['Wake', 'Night'], ['Wake', 'Night']])
check('import: fixed start', bs.groups[0].periods[0].start, [kind: 'time', at: '06:30'])
check('import: sunset offset from text', bs.groups[0].periods[1].start, [kind: 'sunset', offset: -30])
check('import: blank sunrise offset is 0', bs.groups[1].periods[0].start, [kind: 'sunrise', offset: 0])
check('import: ISO time input', bs.groups[1].periods[1].start, [kind: 'time', at: '23:00'])
check('import: mode and fan lower-cased', bc.doc.profiles.find { it.name == 'Wake' }.subMap(['heat', 'fan', 'mode']), [heat: 21.0, fan: 'auto', mode: 'heat'])
check('import: identical cells share a profile', bs.groups.collect { it.periods*.profile }, [['Wake', 'Night'], ['Wake 2', 'Night']])
check('import: Away profile and override', [bc.doc.profiles.find { it.name == 'Away' }?.heat, bc.doc.overrides], [16.0, [[modeId: 4L, profile: 'Away']]])
check('import: eco', [bc.options.eco, bc.eco], [[onOverrides: false, offset: 4.0], true])
check('import: options', bc.options.options, [applyOnStart: false, whilePaused: 'off', onResume: 'restore'])
check('import: devices', [bc.thermostats, bc.pauseSwitch, bc.pauseWhen], [['11', '12'], '21', 'off'])
check('import: restricted while the switch is on', core.convertBuiltin(bSettings + [disabledOff: 'false'], bState, bModes).pauseWhen, 'on')
check('import: no warnings for a clean scheduler', bc.warnings, [])

// variable setpoints, single period without a start
vState = [timeSort: ['Always'], dayGroups: ['1': [true] * 7], dayGroupsList: ['1': 'Mon-Tue-Wed-Thu-Fri-Sat-Sun'],
          'heatAlways.1': 27.5, 'heatAlways.1V': 'comfort']
vc = core.convertBuiltin([schedTypeL: 'Time Periods', therm: ['11': 'Th A']], vState, bModes)
check('import: variable setpoint', vc.doc.profiles.find { it.name == 'Always' }.subMap(['heat', 'heatVar']), [heatVar: 'comfort'])
check('import: lone period without a start runs from midnight', vc.doc.schedules[0].groups[0].periods[0].start, [kind: 'time', at: '00:00'])
check('import: lone period warning', vc.warnings.any { it.contains('Always') && it.contains('00:00') }, true)
check('import: no Away values, no override', vc.doc.overrides, [])
check('import: variable result validates', core.validateConfig(vc.doc, bEnv), [])

// a period with values but no start, among others
nState = bState + ['heatLeave.1': 15.0, timeSort: ['Wake', 'Leave', 'Night']]
nc = core.convertBuiltin(bSettings.findAll { k, v -> !(k in ['timeLeave.1', 'atTimeLeave.1']) }, nState, bModes)
check('import: period without a start skipped', nc.doc.schedules[0].groups[0].periods*.name, ['Wake', 'Night'])
check('import: skipped period warned', nc.warnings.any { it.contains('Leave') }, true)

// hub-mode schedule
mState = [modeTable: ['1': [heat: 21.0, used: true], '2': [heat: 21.0, used: true], '3': [heat: 18.0, used: true],
                      '9': [heat: 17.0, used: true], '4': [heat: 15.0, used: false]], heatAway: 16.0]
mc = core.convertBuiltin([schedTypeL: 'Hub Modes', therm: ['11': 'Th A']], mState, bModes)
check('import: mode schedule', [mc.doc.schedules[0].type, mc.doc.active], ['mode', mc.doc.schedules[0].name])
check('import: identical mode rows merged', mc.doc.schedules[0].rows, [[modes: [1L, 2L], profile: 'Day / Evening'], [modes: [3L], profile: 'Night']])
check('deleted mode row skipped with warning', mc.warnings.any { it.contains('9') }, true)
check('import: mode result validates', core.validateConfig(mc.doc, bEnv), [])

// warnings and errors
wc = core.convertBuiltin(bSettings, bState + [useEcoModeAway: true, manHold: true], bModes - [bModes[3]])
check('import: EcoMode-for-Away warned', wc.warnings.any { it.contains('EcoMode') }, true)
check('import: hold warned', wc.warnings.any { it.contains('hold') }, true)
check('import: no Away mode warned', wc.warnings.any { it.contains('Away mode') }, true)
check('import: no thermostat is an error', core.convertBuiltin(bSettings + [therm: [:]], bState, bModes).errors, ['The scheduler has no thermostat'])
check('import: eco offset out of range warned and left out', core.convertBuiltin(bSettings, bState + [ecoSet: 12], bModes).options.eco, [onOverrides: false])

// shared profiles, empty-list settings, empty schedules (seen on real schedulers)
sState = [timeSort: ['Wake', 'Leave', 'Return', 'Night'], dayGroups: ['1': [true] * 7], dayGroupsList: ['1': 'All'],
          'heatWake.1': 21.0, 'heatLeave.1': 17.0, 'heatReturn.1': 21.0, 'heatNight.1': 17.0]
sSet = [therm: ['11': 'Th A'], 'timeWake.1': 'A specific time', 'atTimeWake.1': '06:00', 'timeLeave.1': 'A specific time', 'atTimeLeave.1': '09:00',
        'timeReturn.1': 'A specific time', 'atTimeReturn.1': '16:00', 'timeNight.1': 'A specific time', 'atTimeNight.1': '22:00']
sc = core.convertBuiltin(sSet, sState, bModes)
check('import: shared profile named after its periods', sc.doc.schedules[0].groups[0].periods*.profile, ['Wake / Return', 'Leave / Night', 'Wake / Return', 'Leave / Night'])
check('import: shared profile result validates', core.validateConfig(sc.doc, bEnv), [])
ec = core.convertBuiltin([therm: ['11': 'Th A'], 'timeAlways.1': []], vState - ['heatAlways.1V': 'comfort'], bModes)
check('import: empty-list start counts as none', ec.doc.schedules[0].groups[0].periods*.start, [[kind: 'time', at: '00:00']])
nothing = core.convertBuiltin([therm: ['11': 'Th A']], [timeSort: ['Wake'], dayGroups: ['1': [true] * 7]], bModes)
check('import: nothing scheduled warned', nothing.warnings.any { it.contains('nothing') }, true)
check('import: empty mode schedule warned', core.convertBuiltin([schedTypeL: 'Hub Modes', therm: ['11': 'Th A']], [modeTable: [:]], bModes).warnings.any { it.contains('nothing') }, true)

// keys read back from a built-in scheduler configured through its own page
kSet = bSettings + ['timeWake.1': 'Variable time', 'timeXWake.1': 'comfortTime', reqOffset: '1.5',
                    days: ['Monday', 'Saturday'], modesR: ['1', '3'],
                    startingX: 'Sunrise', startSunriseOffsetnull: '-30', endingX: 'A specific time', ending: '2026-10-03T22:30:00.000-0400']
kc = core.convertBuiltin(kSet, bState, bModes)
kEnv = bEnv + [vars: ['comfort', 'comfortTime']]
check('import: variable time start', kc.doc.schedules[0].groups[0].periods[0].start, [kind: 'var', name: 'comfortTime'])
check('import: variable time result validates', core.validateConfig(kc.doc, kEnv), [])
check('import: required separation', kc.options.options.separation, 1.5)
check('import: restriction days', kc.options.restrictions.days, [1, 6])
check('import: restriction modes', kc.options.restrictions.modeIds, [1L, 3L])
check('import: restriction window from sunrise offset', kc.options.restrictions.from, [kind: 'sunrise', offset: -30])
check('import: restriction window to a time', kc.options.restrictions.to, [kind: 'time', at: '22:30'])
check('import: restrictions validate', core.validateOptions(kc.options, kEnv), [])
check('import: restrictions imported without warnings', kc.warnings, [])
check('import: no restrictions, none written', bc.options.restrictions, null)
check('import: window end at sunset, no offset', core.convertBuiltin(kSet + [endingX: 'Sunset'], bState, bModes).options.restrictions.to, [kind: 'sunset', offset: 0])
check('import: window with one end only is warned and left out', core.convertBuiltin(kSet + [startingX: 'A specific time', starting: ''], bState, bModes).with { [it.options.restrictions.from, it.options.restrictions.to, it.warnings.any { w -> w.contains('time restriction') }] }, [null, null, true])
check('import: unset window (the built-in default) is silent', core.convertBuiltin(bSettings + [startingX: 'A specific time', starting: '', endingX: 'A specific time', ending: ''], bState, bModes).with { [it.options.restrictions, it.warnings] }, [null, []])
check('import: restriction mode deleted is warned', core.convertBuiltin(kSet + [modesR: ['1', '9']], bState, bModes).with { [it.options.restrictions.modeIds, it.warnings.any { w -> w.contains('9') }] }, [[1L], true])

// Hub Modes schedulers ignore the stored Away values (checked on the hub: Away with no row leaves the thermostat alone)
check('import: Hub Modes scheduler gets no Away override', [mc.doc.overrides, mc.doc.profiles*.name.contains('Away')], [[], false])
check('import: Hub Modes Away row is an ordinary row', core.convertBuiltin([schedTypeL: 'Hub Modes', therm: ['11': 'Th A']], [modeTable: ['4': [heat: 15.0, used: true]], heatAway: 16.0], bModes).doc.with { [it.schedules[0].rows, it.overrides, it.profiles] }, [[[modes: [4L], profile: 'Away']], [], [[name: 'Away', heat: 15.0]]])
check('import: Hub Modes EcoMode-for-Away not warned', core.convertBuiltin([schedTypeL: 'Hub Modes', therm: ['11': 'Th A']], mState + [useEcoModeAway: true], bModes).warnings.any { it.contains('EcoMode') }, false)

// ── occupancy ──
tickedNormal = core.parseJsonLike(normal)
tickedNormal.groups[0].periods[0].useOccupied = true   // Wake (Home 21/24)
tickedNormal.groups[0].periods[1].useOccupied = true   // Leave (Out 19/27); Night left unticked
cfgOcc = cfgBase + [profiles: cfgBase.profiles + [[name: 'Comfort', heat: 20.0, cool: 25.0]], occupancy: [profile: 'Comfort'],
  schedules: [tickedNormal, [name: 'Cottage', type: 'mode', rows: [[modes: [1, 2], profile: 'Home'], [modes: [3], profile: 'Sleep', useOccupied: true]]]]]
occ9 = at9 + [occupied: true]
check('occupied: ticked period takes the higher heat', r(cfgOcc, rt0, occ9).heat, 20.0)
check('occupied: ticked period takes the lower cool', r(cfgOcc, rt0, occ9).cool, 25.0)
check('occupied: profile shows the occupied profile', r(cfgOcc, rt0, occ9).profile, 'Comfort')
check('occupied: target marked occupied', r(cfgOcc, rt0, occ9).occupied, true)
check('occupied: fan stays the period\'s', r(cfgOcc, rt0, ctxAt('2026-10-05', '07:00', [occupied: true])).fan, 'auto')
check('vacant: period values', r(cfgOcc, rt0, at9 + [occupied: false]).with { [it.heat, it.profile, it.occupied] }, [19.0, 'Out', false])
check('no sensor: period values', r(cfgOcc, rt0, at9 + [occupied: null]).heat, 19.0)
check('occupied: unticked period unchanged', r(cfgOcc, rt0, ctxAt('2026-10-05', '23:00', [occupied: true])).with { [it.heat, it.profile] }, [18.0, 'Sleep'])
check('occupied: warmer period keeps its own', r(cfgOcc, rt0, ctxAt('2026-10-05', '07:00', [occupied: true])).with { [it.heat, it.cool, it.profile, it.occupied] }, [21.0, 24.0, 'Home', false])
check('occupied: not applied on a hold', r(cfgOcc, rt0 + [hold: [kind: 'profile', profile: 'Out', end: 'indefinite']], occ9).heat, 19.0)
check('occupied: not applied on a mode override', r(cfgOcc, rt0, occ9 + [modeId: 4L]).heat, 16.0)
check('occupied: not applied while paused', r(cfgOcc, rt0 + [paused: true], occ9).layer, 'paused')
check('occupied: eco on top', r(cfgOcc, rt0 + [eco: true], occ9).with { [it.heat, it.cool] }, [18.0, 27.0])
check('occupied: hub-mode row ticked', r(cfgOcc + [active: 'Cottage'], rt0, occ9 + [modeId: 3L]).with { [it.heat, it.profile] }, [20.0, 'Comfort'])
check('occupied: hub-mode row unticked', r(cfgOcc + [active: 'Cottage'], rt0, occ9 + [modeId: 1L]).profile, 'Home')
check('occupied: profile from a hub variable', r(cfgOcc + [occupancy: [profile: 'Var']], rt0, occ9 + [vars: [comfort: 22.5]]).heat, 22.5)
check('occupied: no occupied profile set', r(cfgOcc - [occupancy: cfgOcc.occupancy], rt0, occ9).with { [it.heat, it.profile] }, [19.0, 'Out'])
vacantTgt = r(cfgOcc, rt0, at9 + [occupied: false])
check('occupied: a flip keeps a next hold', core.holdExpired([end: 'next', transitionKey: vacantTgt.transitionKey, overrideModeId: null], r(cfgOcc, rt0, occ9), at9.now as long), false)
check('merge: blank period heat takes the occupied one', core.occupiedMerge([heat: null, cool: 26.0, profile: 'X'], [heat: 20.0, cool: null, profile: 'C']), [heat: 20.0, cool: 26.0, profile: 'C', occupied: true])
check('merge: blank occupied values change nothing', core.occupiedMerge([heat: 19.0, cool: 27.0, profile: 'Out'], [heat: null, cool: null, profile: 'C']), [heat: 19.0, cool: 27.0, profile: 'Out', occupied: false])
check('merge: missing occupied profile', core.occupiedMerge([heat: 19.0, profile: 'Out'], null), [heat: 19.0, profile: 'Out'])
check('occupied: config validates', core.validateConfig(cfgOcc + [v: 1], env), [])
check('occupied: unknown occupied profile', core.validateConfig(cfgOcc + [occupancy: [profile: 'Gone']], env), ['Occupied profile: unknown profile Gone'])
badTick = core.parseJsonLike(tickedNormal); badTick.groups[0].periods[0].useOccupied = 'yes'
check('occupied: useOccupied must be boolean', core.validateConfig(cfgOcc + [schedules: [badTick]], env).size(), 1)
check('occupied: PUT document keeps occupancy', core.putDocument(cfgOcc).occupancy, [profile: 'Comfort'])
check('occupied: PUT shape rejects text', core.putShapeErrors([profiles: [], schedules: [], active: 'N', occupancy: 'Comfort']), ['config.occupancy must be an object with a profile name'])
check('occupied: PUT shape accepts an object', core.putShapeErrors([profiles: [], schedules: [], active: 'N', occupancy: [profile: 'Comfort']]), [])
// occupancyStep: committed state, reading, date it last changed, now, occupied after, vacant after
t0 = T('2026-10-05', '12:00'); M = 60000L   // untyped: step() reads them
Map step(String c, String r, Long at, long now) { core.occupancyStep(c, r, at, now, 5 * M, 40 * M) }
check('step: same state cancels', step('occupied', 'active', t0, t0 + M), [cancel: true])
check('step: active waits out occupied after', step('vacant', 'active', t0, t0 + M), [at: t0 + 5 * M])
check('step: active past the delay commits', step('vacant', 'active', t0, t0 + 6 * M), [commit: 'occupied', since: t0 + 5 * M])
check('step: inactive waits out vacant after', step('occupied', 'inactive', t0, t0 + 39 * M), [at: t0 + 40 * M])
check('step: inactive past the delay commits', step('occupied', 'inactive', t0, t0 + 40 * M), [commit: 'vacant', since: t0 + 40 * M])
check('step: delay 0 commits at once', core.occupancyStep('vacant', 'active', t0, t0, 0L, 0L), [commit: 'occupied', since: t0])
check('step: first install, inactive commits vacant', step(null, 'inactive', t0, t0 + M), [commit: 'vacant', since: t0 + M])
check('step: first install, long active commits occupied', step(null, 'active', t0, t0 + 60 * M), [commit: 'occupied', since: t0 + 5 * M])
check('step: first install, recent active waits', step(null, 'active', t0, t0 + M), [at: t0 + 5 * M])
check('step: no date counts from now', step('vacant', 'active', null, t0), [at: t0 + 5 * M])
check('step: any other reading is vacant', step('vacant', 'unknown', t0, t0), [cancel: true])

// ── week timeline ──
wkSun = [:]; (-1..7).each { d -> wkSun += sunFor(core.addDays('2026-10-05', d, TZ)) }
wk = core.weekSegments(tickedNormal, ctxAt('2026-10-05', '12:00', [sun: wkSun]), '2026-10-05')
check('week: seven days', wk.size(), 7)
check('week: Monday starts in the previous night period', [wk[0].segs[0].period, wk[0].segs[0].from], ['Night', 0.0])
check('week: Monday periods in order', wk[0].segs*.period, ['Night', 'Wake', 'Leave', 'Night'])
check('week: Wake starts at 06:30', wk[0].segs[1].from, 390.0)
check('week: last segment ends at midnight', wk[0].segs[-1].to, 1440.0)
check('week: occupied tick carried', wk[0].segs.find { it.period == 'Leave' }.useOccupied, true)
check('week: Saturday uses the weekend group', wk[5].segs*.group.unique() - ['Weekdays'], ['Weekend'])
check('week: fall-back day still spans 1440 minutes', core.weekSegments(tickedNormal, ctxAt('2026-10-26', '12:00'), '2026-10-26')[6].segs[-1].to, 1440.0)

// ── schedules by switch ──
// Peak: Low (Sleep 18) from 00:00, Mid (Home 21) from 12:00. Event: Out all day. Cottage: by hub mode.
peak = [id: 2, name: 'Peak', type: 'time', groups: [[name: 'All', days: [1, 2, 3, 4, 5, 6, 7], periods: [
    [name: 'Low', start: [kind: 'time', at: '00:00'], profile: 'Sleep'], [name: 'Mid', start: [kind: 'time', at: '12:00'], profile: 'Home']]]]]
event = [id: 3, name: 'Event', type: 'time', groups: [[name: 'All', days: [1, 2, 3, 4, 5, 6, 7], periods: [
    [name: 'All day', start: [kind: 'time', at: '00:00'], profile: 'Out']]]]]
cottage = [id: 4, name: 'Cottage', type: 'mode', rows: [[modes: [1, 2], profile: 'Home'], [modes: [3], profile: 'Sleep']]]
cfgSw = cfgBase + [schedules: [normal + [id: 1], peak, event, cottage]]
askA = [name: 'Peak switch', state: 'on']
Map asking(String... ids) { ids.collectEntries { [(it): askA] } }
check('switch: none asks, default schedule', r(cfgSw, rt0, at9).with { [it.heat, it.schedule, it.scheduleId] }, [19.0, 'Normal', 1])
check('switch: one asks', r(cfgSw, rt0, at9 + [scheduleAsks: asking('2')]).with { [it.heat, it.profile, it.schedule] }, [18.0, 'Sleep', 'Peak'])
check('switch: two ask, list order wins', core.effectiveSchedule(cfgSw, at9 + [scheduleAsks: asking('3', '2')]).name, 'Peak')
check('switch: two ask, reordered list', core.effectiveSchedule(cfgSw + [schedules: [normal + [id: 1], event, peak, cottage]], at9 + [scheduleAsks: asking('2', '3')]).name, 'Event')
check('switch: an ask for the default schedule runs it', core.effectiveSchedule(cfgSw, at9 + [scheduleAsks: asking('1', '2')]).name, 'Normal')
check('switch: ask for an unknown id is ignored', core.effectiveSchedule(cfgSw, at9 + [scheduleAsks: asking('9')]).name, 'Normal')
check('switchAsk: on list switch on', core.switchAsk([[name: 'A', value: 'on']], []), [name: 'A', state: 'on'])
check('switchAsk: on list switch off', core.switchAsk([[name: 'A', value: 'off']], []), null)
check('switchAsk: off list switch off', core.switchAsk([], [[name: 'B', value: 'off']]), [name: 'B', state: 'off'])
check('switchAsk: off list switch on', core.switchAsk(null, [[name: 'B', value: 'on']]), null)
check('switchAsk: on list first', core.switchAsk([[name: 'A', value: 'on']], [[name: 'B', value: 'off']]).name, 'A')
// Two switches in one list, the second on before the first goes off: an ask at every step.
check('two switches: first on', core.switchAsk([[name: 'A', value: 'on'], [name: 'B', value: 'off']], []).name, 'A')
check('two switches: both on', core.switchAsk([[name: 'A', value: 'on'], [name: 'B', value: 'on']], []).name, 'A')
check('two switches: first off, second on', core.switchAsk([[name: 'A', value: 'off'], [name: 'B', value: 'on']], []).name, 'B')
check('two switches: both off', core.switchAsk([[name: 'A', value: 'off'], [name: 'B', value: 'off']], []), null)
check('switch under Away override: override wins', r(cfgSw, rt0, at9 + [modeId: 4L, scheduleAsks: asking('2')]).with { [it.layer, it.profile, it.heat] }, ['mode', 'Away', 16.0])
check('leaving the override returns to the switch schedule', r(cfgSw, rt0, at9 + [modeId: 1L, scheduleAsks: asking('2')]).with { [it.layer, it.heat, it.schedule] }, ['schedule', 18.0, 'Peak'])
check('switch under a hold: hold wins', r(cfgSw, rt0 + [hold: [kind: 'profile', profile: 'Home', end: 'indefinite']], at9 + [scheduleAsks: asking('2')]).with { [it.layer, it.heat] }, ['hold', 21.0])
check('switch while paused: paused', r(cfgSw, rt0 + [paused: true], at9 + [scheduleAsks: asking('2')]).with { [it.layer, it.scheduleId] }, ['paused', 2])
check('switch: eco on the switch schedule', r(cfgSw, rt0 + [eco: true], at9 + [scheduleAsks: asking('2')]).heat, 16.0)
check('switch: next transition from the active schedule', core.nextWake(cfgSw, rt0, at9 + [scheduleAsks: asking('2')]), T('2026-10-05', '12:00'))
check('switch: no ask, next transition from the default', core.nextWake(cfgSw, rt0, at9), T('2026-10-05', '22:00'))
check('switch: next period of the active schedule', core.nextTransitionOf(core.effectiveSchedule(cfgSw, at9 + [scheduleAsks: asking('2')]), at9).period, 'Mid')
swTgt = r(cfgSw, rt0, at9)
swHold = [end: 'next', transitionKey: swTgt.transitionKey, overrideModeId: null, scheduleId: swTgt.scheduleId]
check('next hold kept while the active schedule stays', core.holdExpired(swHold, r(cfgSw, rt0, at9), at9.now as long), false)
check('next hold ends when a switch picks another schedule', core.holdExpired(swHold, r(cfgSw, rt0, at9 + [scheduleAsks: asking('2')]), at9.now as long), true)
check('next hold set on the switch schedule ends when the switch clears', core.holdExpired(swHold + [scheduleId: 2, transitionKey: r(cfgSw, rt0, at9 + [scheduleAsks: asking('2')]).transitionKey], swTgt, at9.now as long), true)
twin = core.parseJsonLike(normal) + [id: 5, name: 'Twin']
cfgTwin = cfgBase + [schedules: [normal + [id: 1], twin]]
check('twin schedule has the same transition key', r(cfgTwin, rt0, at9 + [scheduleAsks: asking('5')]).transitionKey, swTgt.transitionKey)
check('next hold ends on a change to a schedule with the same period names', core.holdExpired(swHold, r(cfgTwin, rt0, at9 + [scheduleAsks: asking('5')]), at9.now as long), true)
check('hold without a schedule id (before 0.6.0) keeps the old rule', core.holdExpired(swHold - [scheduleId: 1], r(cfgTwin, rt0, at9 + [scheduleAsks: asking('5')]), at9.now as long), false)
check('indefinite hold kept across a schedule change', core.holdExpired([end: 'indefinite', scheduleId: 1], r(cfgSw, rt0, at9 + [scheduleAsks: asking('2')]), at9.now as long), false)
check('hub-mode schedule selected by switch', r(cfgSw, rt0, at9 + [modeId: 3L, scheduleAsks: asking('4')]).with { [it.profile, it.transitionKey, it.schedule] }, ['Sleep', 'mode|3', 'Cottage'])
check('hub-mode schedule by switch: no wake from transitions', core.nextWake(cfgSw, rt0, at9 + [scheduleAsks: asking('4')]), T('2026-10-06', '00:00'))
// rename, delete, copy
renamed = core.parseJsonLike(cfgSw); renamed.schedules[1].name = 'Peak day'
check('rename keeps the id', [core.assignScheduleIds(renamed.schedules, cfgSw.schedules), renamed.schedules[1].id], [false, 2])
check('renamed schedule still selected by its id', core.effectiveSchedule(renamed, at9 + [scheduleAsks: asking('2')]).name, 'Peak day')
deleted = cfgSw + [schedules: cfgSw.schedules.findAll { it.id != 2 }]
check('deleted switch schedule: falls back to the default', core.effectiveSchedule(deleted, at9 + [scheduleAsks: asking('2')]).name, 'Normal')
check('copy gets a new id', core.nextScheduleId(cfgSw.schedules), 5)
noIds = [[name: 'Normal'], [name: 'Peak'], [name: 'New']]
check('PUT without ids keeps ids by name', [core.assignScheduleIds(noIds, cfgSw.schedules), noIds*.id], [true, [1, 2, 5]])
check('a new schedule never takes a dropped id', { List x = [[id: 1, name: 'Normal'], [name: 'Fresh']]; core.assignScheduleIds(x, cfgSw.schedules); x*.id }(), [1, 5])
check('a name match whose id is taken gets a new id', { List x = [[id: 2, name: 'Normal'], [name: 'Peak']]; core.assignScheduleIds(x, cfgSw.schedules); x*.id }(), [2, 5])
// validation and backward compatibility
check('switch config validates', core.validateConfig(cfgSw + [v: 1], env), [])
check('config without ids validates', core.validateConfig(cfgBase + [v: 1], env), [])
check('schedule id used twice', core.validateConfig(cfgSw + [schedules: [normal + [id: 1], peak + [id: 1]]], env), ['Schedule id used twice: 1'])
check('schedule id must be a whole number', core.validateConfig(cfgSw + [schedules: [normal + [id: 'x']]], env), ['Schedule Normal: id must be a whole number above 0'])
check('schedule id must be above 0', core.validateConfig(cfgSw + [schedules: [normal + [id: 0]]], env).size(), 1)
check('unknown default schedule named as default', core.validateConfig(cfgBase + [active: 'Nope'], env), ['Default schedule Nope does not exist'])
check('no ids: default schedule, asks ignored', r(cfgBase, rt0, at9 + [scheduleAsks: asking('1', '2')]).with { [it.profile, it.scheduleId] }, ['Out', null])
check('no ids: same target as with ids', r(cfgBase, rt0, at9).subMap(['layer', 'profile', 'heat', 'cool', 'transitionKey']), swTgt.subMap(['layer', 'profile', 'heat', 'cool', 'transitionKey']))
migrated = core.parseJsonLike(cfgBase)
check('migration adds ids in list order', [core.assignScheduleIds(migrated.schedules, []), migrated.schedules*.id], [true, [1, 2]])
check('migration is idempotent', core.assignScheduleIds(migrated.schedules, []), false)
check('migrated config resolves as before', r(migrated, rt0, at9).with { [it.heat, it.transitionKey] }, [19.0, swTgt.transitionKey])
check('default config has an id', core.defaultConfig('C').schedules[0].id, 1)

// ══ later tasks append cases above this line ══
println "${passed} passed, ${failed} failed"
System.exit(failed ? 1 : 0)
