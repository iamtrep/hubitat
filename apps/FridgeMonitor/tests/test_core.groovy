// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Core unit tests for Fridge Monitor. Parses the block between the "Core (pure)" and "End core"
// markers of the shipped app file and runs it, so the tests bind to shipped code.
// Two parts: hand-built sequences, one per transition of the design's state machine, and the
// labelled windows of real plug history in fixtures/ (hand labels, never the code's output).
// Run under the pinned Groovy 2.4.21 jar:
//   java -cp groovy-all-2.4.21.jar groovy.ui.GroovyMain <this file>

import groovy.json.JsonSlurper

File here = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
String src = new File(here.parentFile, 'FridgeMonitor.groovy').text
int a = src.indexOf('// ── Core (pure)'), b = src.indexOf('// ── End core')
if (a < 0 || b < a) { println '[FAIL] core markers not found'; System.exit(2) }
core = new GroovyShell().parse('import groovy.transform.CompileStatic; ' + src.substring(a, b))   // same line keeps line numbers

passed = 0; failed = 0   // binding variables: script methods can't see typed locals
void check(String name, Object got, Object want) {
    if (got == want) { passed++ }
    else { failed++; println "[FAIL] ${name}: expected ${want}, got ${got}" }
}

S = 1000L
MIN = 60000L
Map cfg(String fridge, Map over = [:]) {
    Map c = [surgeFloor: 700G, tripLo: 5G, tripHi: 20G, lightLo: 25G, lightHi: 90G, runLo: 100G, defrostLo: 450G,
             settleMs: 20 * S, defrostSettleMs: 120 * S, tripWindowMs: 30 * S, ajarMs: 3 * MIN, ajarRepeatMs: 10 * MIN,
             refreshWaitMs: 30 * S, lightCheckMs: 10 * S, longRunMs: 120 * MIN, stallMs: 20 * MIN, silentMs: 75 * MIN,
             burstCount: 3, notCoolingMs: 3 * 60 * MIN, noDefrostMs: null, defrostLongMs: 15 * MIN, hasContacts: false,
             stepLo: 30G, stepHi: 50G, rampMs: 30 * S, startCheckMs: 75 * S, lightMarginW: 15G, pendMs: 120 * S,
             warmLimit: 6G, warmClear: 0.5G, warmFall: 0.75G, warmGraceMs: 30 * MIN, warmWindowMs: 90 * MIN, warmAvgMs: 15 * MIN, tempUnit: '°C', tempHolds: true]
    if (fridge == 'kitchen') c.putAll([tripLo: null, tripHi: null, lightLo: 33G, lightHi: 52G, hasContacts: true])   // its hub settings
    c.putAll(over)
    return c
}

// Feeds inputs (each with t in ms) through stepFridge in time order, firing each wake time that
// falls before the next input, then ticking to endMs. Returns every effect with the time it was
// produced at.
List<Map> replay(List<Map> inputs, Map c, long endMs, List doorIds = [], Map seed = [:]) {
    Map st = core.newFridge(doorIds)
    st.putAll(seed)
    Long wake = null
    List<Map> out = []
    Closure run = { Map input, long nowMs ->
        Map r = core.stepFridge(st, input, c, nowMs)
        r.fx.each { Map e -> out << (e + [at: nowMs]) }
        wake = r.wakeAt as Long
    }
    for (Map input : inputs.sort { it.t }) {
        while (wake != null && wake < (input.t as long)) run([type: 'tick'], wake)
        run(input, input.t as long)
    }
    while (wake != null && wake <= endMs) run([type: 'tick'], wake)
    return out
}

List<Map> pw(List<List> pairs) { pairs.collect { [type: 'power', t: ((it[0] as BigDecimal) * 1000).longValue(), v: it[1]] } }
List<Map> eff(List<Map> fx, String e) { fx.findAll { it.e == e } }
List<String> states(List<Map> fx) { fx.findAll { it.e == 'attr' && it.name == 'fridgeState' }.collect { it.value } }

// ── Hand-built sequences: the arrows of design §4.2 ──
Map bc = cfg('basement')

List<Map> fx = replay(pw([[0, 0.5], [60, 150], [600, 0.5]]), bc, 700 * S)
check('a run that holds is a good start, from its first reading', eff(fx, 'good').collect { it.t }, [60 * S])
check('idle → running → idle', states(fx), ['idle', 'running', 'idle'])
check('the run ends at the first reading below the band', eff(fx, 'runEnd').collect { [it.start, it.end] }, [[60 * S, 600 * S]])

fx = replay(pw([[0, 0.5], [60, 150], [70, 0.5]]), bc, 200 * S)
check('a run shorter than the settle time is not a start', eff(fx, 'good'), [])

fx = replay(pw([[0, 0.5], [60, 950], [70, 11], [400, 0.5], [420, 150], [900, 0.5]]), bc, 1000 * S)
check('surge then trip is a failed start at the surge', eff(fx, 'fail').collect { [it.t, it.relay] }, [[60 * S, false]])
check('idle → starting → tripped → running → idle (tripped holds until the next start)', states(fx), ['idle', 'starting', 'tripped', 'running', 'idle'])

fx = replay(pw([[0, 0.5], [60, 950], [63, 27], [73, 970], [83, 11]]), bc, 200 * S)
check('two surges seconds apart are one attempt', eff(fx, 'fail').collect { it.t }, [60 * S])

fx = replay(pw([[0, 0.5], [60, 950], [70, 257], [74, 11]]), bc, 200 * S)
check('a reading between surge and trip does not end the attempt', eff(fx, 'fail').size(), 1)

fx = replay(pw([[0, 0.5], [60, 950], [100, 11]]), bc, 200 * S)
check('a trip 40 s after the surge is outside the window', eff(fx, 'fail').collect { it.t }, [60 * S])
check('... decided by the next report when the surge still stands at the window end', eff(fx, 'fail').collect { it.at }, [100 * S])

fx = replay(pw([[0, 0.5], [60, 950], [80, 0.5], [200, 150]]), bc, 400 * S)
check('a surge then idle at the window end is a failed start, at the window end', eff(fx, 'fail').collect { it.at }, [90 * S + 1])

fx = replay(pw([[0, 0.5], [60, 986], [92, 152], [600, 0.5]]), bc, 700 * S)
check('a surge reported until a late run reading is a good start', [eff(fx, 'good').size(), eff(fx, 'fail').size()], [1, 0])

fx = replay(pw([[0, 0.5], [60.900, 820], [70.950, 166], [600, 0.5]]), bc, 700 * S)
check('a run that settles just after the trip window still makes a good start', [eff(fx, 'good').size(), eff(fx, 'fail').size()], [1, 0])

fx = replay(pw([[0, 0.5], [60, 950], [65, 160], [600, 0.5]]), bc, 700 * S)
check('surge then a run is a good start', [eff(fx, 'good').size(), eff(fx, 'fail').size()], [1, 0])

fx = replay(pw([[0, 0.5], [60, 950], [70, 3.7]]) + [[type: 'switch', value: 'off', t: 80 * S, commanded: false]], bc, 300 * S)
check('a surge the relay cuts is a failed start by the relay', eff(fx, 'fail').collect { it.relay }, [true])
check('a relay off not commanded raises relayTrip', eff(fx, 'alert').collect { [it.name, it.on] }, [['relayTrip', true]])
check('off while the relay is off', states(fx).last(), 'off')

fx = replay(pw([[0, 0.5], [60, 950], [70, 11]]), bc, 30 * MIN)
check('tripped past the stall time raises stalled', eff(fx, 'alert').collect { [it.name, it.on, it.at] }, [['stalled', true, 70 * S + 20 * MIN]])
check('... and the state is stalled', states(fx).last(), 'stalled')

fx = replay(pw([[0, 0.5], [60, 560], [460, 0.5], [2200, 150], [5000, 0.5]]), bc, 6000 * S)
check('a defrost that holds, from its first reading', eff(fx, 'defrost').collect { it.start }, [60 * S])
check('the defrost ends at the first reading below', eff(fx, 'defrostEnd').collect { it.end }, [460 * S])
check('the next run is the recovery run', eff(fx, 'runEnd').collect { it.recovery }, [true])
check('idle → defrost → idle → running → idle', states(fx), ['idle', 'defrost', 'idle', 'running', 'idle'])

fx = replay(pw([[0, 0.5], [60, 587], [123, 135], [600, 0.5]]), bc, 700 * S)
check('a 63 s hold in the defrost band is not a defrost (real ones last 5.7–7 min)', [eff(fx, 'defrost').size(), eff(fx, 'good').size()], [0, 1])

fx = replay(pw([[0, 0.5], [60, 150], [60 + 50 * 60, 140], [60 + 100 * 60, 150], [60 + 130 * 60, 0.5]]), bc, 140 * MIN)   // the plug reports at least hourly
check('a run past the long-run limit raises longRun, cleared at its end',
      eff(fx, 'alert').collect { [it.name, it.on, it.at] }, [['longRun', true, 60 * S + 120 * MIN], ['longRun', false, 60 * S + 130 * MIN]])

fx = replay(pw([[0, 0.5]]), bc, 80 * MIN)
check('no reading for 75 min raises plugSilent', eff(fx, 'alert').collect { [it.name, it.at] }, [['plugSilent', 75 * MIN]])

// ── Warm and not cooling: a grace period, then a minimum fall over the window ──
// Temperatures every 15 min for 12 h, from a function of the hour. The plug reports hourly.
List<Map> tp(List<List> pairs) { pairs.collect { [type: 'temp', t: ((it[0] as BigDecimal) * MIN).longValue(), v: it[1]] } }
List<Map> every15(Closure f, int hours = 12) { tp((0..(hours * 4)).collect { int i -> [i * 15, (f(i / 4.0G) as BigDecimal).setScale(2, BigDecimal.ROUND_HALF_UP)] }) }
List<Map> plugOn(BigDecimal w, int hours = 12) { pw((0..hours).collect { [it * 3600, w] }) }
List warmFx(List<Map> l) { eff(l, 'alert').findAll { it.name == 'warmNotCooling' }.collect { [it.on, it.at] } }
List longFx(List<Map> l) { eff(l, 'alert').findAll { it.name == 'longRun' }.collect { [it.on, it.at] } }
Closure bump = { BigDecimal h -> [0G, 1.5G - 1.5G * (h - 3.5G).abs() / 0.75G].max() }     // a defrost from 3 h: +1.5, gone at 4.25 h
// The plug through the same defrost, 3:00 to 3:07.
List<Map> plugDefrost = pw([[0, 150], [3600, 150], [7200, 150], [10800, 560], [11220, 0.5], [12000, 150]] + (4..12).collect { [it * 3600, 150] })
long H = 60 * MIN

fx = replay(plugOn(150G) + every15 { 9G }, bc, 12 * H)
check('stuck warm: at the grace plus the window', warmFx(fx), [[true, 2 * H]])
check('... the message says the compressor runs, with both temperatures', eff(fx, 'alert').find { it.name == 'warmNotCooling' }.text, 'compressor running, 9.0 °C now, 9.0 °C 90 min ago')
check('... and the long run is left to it', longFx(fx), [])

fx = replay(plugOn(0.5G) + every15 { 1.5G + it }, bc, 12 * H)
check('warming with the compressor off: 2 h after the first reading above the limit (4:45)', warmFx(fx), [[true, 4 * H + 45 * MIN + 2 * H]])
check('... the message says the compressor is off', eff(fx, 'alert').find { it.name == 'warmNotCooling' }.text.startsWith('compressor off, '), true)

fx = replay(plugOn(150G) + every15 { (it * 4).intValue() % 2 ? 6.2G : 5.8G }, bc, 12 * H)
check('hovering either side of the limit is one episode, from the first reading above it', warmFx(fx), [[true, 15 * MIN + 2 * H]])

fx = replay(plugOn(150G) + every15 { [7.5G, 10G - 2G * it].max() }, bc, 12 * H)
check('a fall that stops at 7.5: alert at the minute the average 90 min before drops under 8.25 (2:37:30)', warmFx(fx), [[true, 2 * H + 38 * MIN]])

fx = replay(plugOn(150G) + every15 { 10G - 0.35G * it }, bc, 12 * H)
check('falling only 0.35 an hour alerts at the first check', warmFx(fx), [[true, 2 * H]])

fx = replay(plugOn(150G) + every15 { 10G - it }, bc, 12 * H)
check('a load falling 1 an hour: no alert', warmFx(fx), [])
check('... and no long-run alert, with the run noted once', [longFx(fx), eff(fx, 'longHeld').collect { it.at }], [[], [2 * H]])

fx = replay(plugDefrost + every15 { 9G + bump(it) }, bc, 12 * H)
check('stuck warm, a defrost at 3 h: already alerted', warmFx(fx), [[true, 2 * H]])
fx = replay(plugDefrost + every15 { it < 2.5G ? 1.5G : 9G + bump(it) }, bc, 12 * H)
check('a defrost in the episode starts the wait again; its own fall-back passes until the average 90 min before drops under 9.75 (5:37:30)', warmFx(fx), [[true, 5 * H + 38 * MIN]])
fx = replay(plugDefrost + every15 { it < 2.5G ? 1.5G : 9G }, bc, 12 * H)
check('... with no rise from the defrost, 2 h after its end', warmFx(fx), [[true, 11220 * S + 2 * H]])
fx = replay(plugDefrost + every15 { 12G - it + bump(it) }, bc, 12 * H)
check('a load falling 1 an hour, with a defrost: no alert', warmFx(fx), [])
fx = replay(plugDefrost + every15 { 1.5G + 2G * bump(it) }, bc, 12 * H)
check('a defrost bump under the limit: no alert', warmFx(fx), [])

fx = replay(plugOn(150G) + tp([[0, 9], [30, 9], [60, 9], [90, 9], [120, 9], [135, 5.6], [150, 5.5]]), bc, 3 * H)
check('cleared at 0.5 under the limit, not before', warmFx(fx), [[true, 2 * H], [false, 150 * MIN]])
fx = replay(plugOn(150G) + tp([[0, 6.0], [30, 6.0], [60, 6.0], [90, 6.0], [120, 6.0], [150, 6.0], [180, 6.0]]), bc, 3 * H)
check('at the limit is not above it', warmFx(fx), [])
fx = replay(plugOn(150G) + tp([[0, 9], [30, 9], [60, 9], [90, 9], [100, 8.25]]), bc, 125 * MIN)
check('a fall of exactly the minimum passes', warmFx(fx), [])
fx = replay(plugOn(150G) + tp([[0, 9], [30, 9], [60, 9], [90, 9], [100, 8.26]]), bc, 125 * MIN)
check('... 0.01 less does not', warmFx(fx), [[true, 2 * H]])

// The averages move with time alone, with no new report.
fx = replay(plugOn(150G) + tp([[0, 9], [40, 8], [100, 7.5]]), bc, 150 * MIN)
check('the alert comes as the older reading leaves the average (9 to 8 at 0:40: under 8.25 at 2:21:15)', warmFx(fx), [[true, 142 * MIN]])

// A real recovery after a load of groceries (minutes, °C): the fridge cooled, with an hour almost
// level. Single readings 90 min apart differ by as little as 0.56 there.
fx = replay(plugOn(130G, 5) + tp([
                [0, 4.68], [0.03, 4.62], [0.69, 5.2], [1.65, 5.81], [2.94, 6.37], [4.46, 7.22], [6.73, 7.81],
                [9.63, 8.33], [10.55, 8.85], [15.06, 9.04], [15.61, 9.36], [30.09, 9.39], [45.12, 9.31],
                [59.07, 8.86], [60.15, 8.57], [75.18, 8.65], [88.9, 8.32], [90.07, 7.81], [90.2, 7.83],
                [105.22, 8.04], [120.24, 7.37], [121.11, 7.25], [135.26, 7.33], [150.3, 7.43], [165.3, 7.25],
                [180.32, 7.2], [180.52, 6.74], [195.35, 6.64], [208.77, 6.24], [210.35, 5.95], [211.22, 5.74],
                [225.42, 5.99], [240.42, 5.91], [249.28, 5.22], [255.44, 5.37]]), bc, 5 * H)
check('a real grocery load: no alert', [warmFx(fx), longFx(fx)], [[], []])

// The sensor silent for silentMs (75 min): no judgement on it, and the long-run alert is back.
fx = replay(plugOn(150G) + tp([[0, 9], [15, 9], [30, 9]]), bc, 4 * H)
check('a silent sensor is not evidence of not cooling', warmFx(fx), [])
check('... the long run alerts as without one', longFx(fx), [[true, 2 * H]])
fx = replay(plugOn(150G) + tp((0..10).collect { [it * 15, 2] }), bc, 5 * H)
check('silent after 2:30: the held long run alerts 75 min later', longFx(fx), [[true, 3 * H + 45 * MIN]])
fx = replay(plugOn(150G) + every15 { 2G }, cfg('basement', [tempHolds: false]), 4 * H)
check('with its alert turned off, the sensor holds nothing back', longFx(fx), [[true, 2 * H]])

// State as the hub stores it (through JSON), and a restart in the middle of an episode.
Map jst = core.newFridge([])
Closure jstep = { Map input, long at -> Map r = core.stepFridge(jst, input, bc, at); jst = new JsonSlurper().parseText(groovy.json.JsonOutput.toJson(r.st)) as Map; r }
jstep([type: 'power', v: '150', t: 0L], 0L)
(0..7).each { jstep([type: 'temp', v: '9.0', t: it * 15 * MIN], it * 15 * MIN) }
core.resetAfterGap(jst)
jstep([type: 'temp', v: '9.0', t: 118 * MIN], 118 * MIN)
check('an episode survives storage and a restart: not yet at 1:59', eff(jstep([type: 'tick'], 119 * MIN).fx, 'alert').findAll { it.name == 'warmNotCooling' }, [])
check('... the next wake is the first check', jstep([type: 'tick'], 119 * MIN).wakeAt, 2 * H)
check('... and alerts at 2:00', eff(jstep([type: 'tick'], 2 * H).fx, 'alert').collect { it.name }, ['warmNotCooling'])

Map wst = core.newFridge([])
wst.putAll([warm: [at: 0L, from: 0L, temps: [[0L, 9G]]], defrostOn: true, tempV: 9G, tempAt: 170 * MIN])
core.resetAfterGap(wst)
check('a defrost cut by a restart starts the wait again', eff(core.stepFridge(wst, [type: 'tick'], bc, 180 * MIN).fx, 'alert'), [])
check('... from the first check after it', core.nextWake(wst, bc, 180 * MIN), 300 * MIN)
check('another sensor: the episode and its alert are gone',
      core.resetTemp([tempV: 9G, tempAt: 1L, warm: [at: 1L], alerts: [warmNotCooling: 1L, longRun: 2L]]), [tempV: null, tempAt: null, warm: null, alerts: [longRun: 2L]])

// Door, kitchen: contact OR light; a refresh before trusting the light alone.
Map kc = cfg('kitchen')
fx = replay(pw([[0, 0.1]]) + [[type: 'contact', door: 0, value: 'open', t: 10 * S], [type: 'contact', door: 0, value: 'closed', t: 300 * S]], kc, 400 * S, [0])
check('a contact open past the limit raises doorAjar, closing clears it',
      eff(fx, 'alert').collect { [it.name, it.on, it.at] }, [['doorAjar', true, 190 * S], ['doorAjar', false, 300 * S]])
check('a contact open 10 s with no light: lightOk false', fx.findAll { it.e == 'attr' && it.name == 'lightOk' }.collect { it.value }, ['true', 'false'])

fx = replay(pw([[0, 0.1], [10, 40], [220, 40]]), kc, 300 * S, [0])
check('the light alone: a refresh at the limit, then doorAjar on the answer',
      [eff(fx, 'refresh').collect { it.t }, eff(fx, 'alert').collect { [it.name, it.on, it.at] }], [[190 * S], [['doorAjar', true, 220 * S]]])
check('the light with every contact closed: contactOk false', fx.findAll { it.e == 'attr' && it.name == 'contactOk' }.collect { it.value }, ['true', 'false'])

fx = replay(pw([[0, 0.1], [10, 40], [200, 0.1]]), kc, 300 * S, [0])
check('the refresh answered below the light band raises nothing', eff(fx, 'alert'), [])

fx = replay(pw([[0, 0.1], [10, 40]]), kc, 300 * S, [0])
check('an unanswered refresh raises plugSilent, never doorAjar', eff(fx, 'alert').collect { [it.name, it.at] }, [['plugSilent', 220 * S]])

// The light during a run: a rise of a light's size over the settled run level (design §4.2).
List doorOf(List<Map> fx) { fx.findAll { it.e == 'attr' && it.name == 'door' }.collect { [it.value, it.at] } }
List opensOf(List<Map> fx) { eff(fx, 'opening').collect { [it.start, it.end, it.light] } }
Map learned = [runLevels: [140G] * 10]   // a run level of 140 W

fx = replay(pw([[0, 0.5], [60, 140], [200, 180], [210, 140], [900, 0.5]]), bc, 1000 * S)
check('a step during a run opens the door, its drop closes it', doorOf(fx), [['open', 200 * S], ['closed', 210 * S]])
check('the opening is counted once the run goes on 2 min past it', [opensOf(fx), eff(fx, 'opening')[0]?.at], [[[200 * S, 210 * S, true]], 330 * S])

fx = replay(pw([[0, 0.5], [60, 140], [200, 180], [205, 140], [260, 0.5]]), bc, 600 * S)
check('a step that ends within 2 min of the run stopping is not counted', [doorOf(fx).size(), opensOf(fx)], [2, []])

fx = replay(pw([[0, 0.5], [60, 140], [200, 180], [205, 30], [215, 0.5]]), bc, 600 * S)
check('a step whose light ends with the run is not counted', opensOf(fx), [])

fx = replay(pw([[0, 0.5], [60, 140], [70, 180], [80, 140]]), bc, 300 * S)
check('no step during the start ramp', doorOf(fx), [])

fx = replay(pw([[0, 0.5], [60, 140], [200, 180], [228, 169], [236, 157], [257, 147]]), bc, 400 * S)
check('a rise that fades out in steps ends once back near the level under it', doorOf(fx), [['open', 200 * S], ['closed', 236 * S]])

fx = replay(pw([[0, 0.5], [60, 140], [200, 180], [400, 40], [430, 0.5]]), bc, 600 * S)
check('the compressor stops with the light on: the door stays open until the light goes',
      [doorOf(fx), opensOf(fx)], [[['open', 200 * S], ['closed', 430 * S]], [[200 * S, 430 * S, true]]])
check('… and the light past the limit is checked by a refresh, answered by the light alone',
      [eff(fx, 'refresh').collect { it.t }, eff(fx, 'alert').collect { [it.name, it.on, it.at] }],
      [[380 * S], [['doorAjar', true, 400 * S], ['doorAjar', false, 430 * S]]])

fx = replay(pw([[0, 0.5], [60, 140], [200, 180], [400, 181]]), bc, 500 * S)
check('a light seen in a run past the limit: refresh, then doorAjar on a reading that still shows it',
      [eff(fx, 'refresh').collect { it.t }, eff(fx, 'alert').collect { [it.name, it.on, it.at] }], [[380 * S], [['doorAjar', true, 400 * S]]])

// The compressor starts with the light on: the start ramp can't show it; 75 s into the run the
// level decides against the learned run level.
fx = replay(pw([[0, 0.5], [10, 40], [100, 950], [105, 190], [200, 185], [400, 140], [1200, 0.5]]), bc, 1300 * S, [], learned)
check('a door left open that starts the compressor stays open through the start', doorOf(fx), [['open', 10 * S], ['closed', 400 * S]])
check('… and doorAjar, once a refresh past the start check shows the light, stays raised until it drops',
      [eff(fx, 'refresh').collect { it.t }, eff(fx, 'alert').collect { [it.name, it.on, it.at] }],
      [[190 * S], [['doorAjar', true, 200 * S], ['doorAjar', false, 400 * S]]])

fx = replay(pw([[0, 0.5], [10, 40], [100, 950], [105, 150], [180, 141], [900, 0.5]]), bc, 1000 * S, [], learned)
check('a start with the light on and the run level normal at 75 s: the door closed at the start',
      [doorOf(fx), opensOf(fx)], [[['open', 10 * S], ['closed', 180 * S]], [[10 * S, 100 * S, true]]])

fx = replay(pw([[0, 0.5], [10, 40], [100, 950], [105, 190], [200, 185]]), bc, 300 * S)
check('before the run level is learned, a start ends the light', doorOf(fx), [['open', 10 * S], ['closed', 180 * S]])

Map lst = core.newFridge([])
[[0, 0.5], [60, 140], [200, 141], [300, 0.5]].each { core.stepFridge(lst, [type: 'power', v: it[1], t: (it[0] * S) as long], bc, (it[0] * S) as long); core.stepFridge(lst, [type: 'tick'], bc, (it[0] * S + 80 * S) as long) }
check('the level standing 75 s into the run is recorded', lst.runLevels, [140G])

// Kitchen: a run's light that came with a door is that door's.
fx = replay(pw([[0, 0.1], [60, 120], [200, 160], [215.5, 120]]) +
            [[type: 'contact', door: 0, value: 'open', t: 199 * S], [type: 'contact', door: 0, value: 'closed', t: 215 * S]], kc, 400 * S, [0])
check('with a contact, the door closes with the contact, not the light\'s drop a moment later', doorOf(fx), [['open', 199 * S], ['closed', 215 * S]])
check('… and the opening counts as the contact\'s', opensOf(fx), [[199 * S, 215 * S, false]])
fx = replay(pw([[0, 0.1], [60, 120], [200, 160]]) +
            [[type: 'contact', door: 0, value: 'open', t: 199 * S], [type: 'contact', door: 0, value: 'closed', t: 215 * S]], kc, 300 * S, [0])
check('a run light that stays after the contact closes counts alone from the close', doorOf(fx), [['open', 199 * S], ['closed', 215 * S], ['open', 235 * S]])

fx = replay(pw([[0, 0.5], [60, 950], [70, 11], [400, 950], [410, 11], [700, 950], [710, 11], [1000, 150], [1600, 0.5]]), bc, 1700 * S)
check('three failed starts in a row raise burst; a good start clears it',
      eff(fx, 'alert').collect { [it.name, it.on, it.at] }, [['burst', true, 710 * S], ['burst', false, 1020 * S]])

fx = replay(pw([[0, 150], [60, 0.5], [3600, 0.6], [7200, 0.5], [10800, 0.6], [11000, 150], [11600, 0.5]]), bc, 12000 * S)
check('no run for 3 h raises notCooling; the next run clears it',
      eff(fx, 'alert').collect { [it.name, it.on, it.at] }, [['notCooling', true, 60 * S + 180 * MIN], ['notCooling', false, 11020 * S]])

fx = replay(pw([[0, 0.5], [60, 560], [60 + 16 * 60, 0.5]]), bc, 30 * MIN)
check('a defrost past its limit raises defrostLong, cleared at its end',
      eff(fx, 'alert').collect { [it.name, it.on, it.at] }, [['defrostLong', true, 60 * S + 15 * MIN], ['defrostLong', false, 60 * S + 16 * MIN]])

fx = replay(pw([[0, 0.5], [60, 560], [460, 0.5], [3600, 0.6], [7200, 0.5]]), cfg('basement', [noDefrostMs: 2 * 60 * MIN, notCoolingMs: null]), 8000 * S)
check('no defrost for the limit raises noDefrost', eff(fx, 'alert').collect { [it.name, it.at] }, [['noDefrost', 460 * S + 120 * MIN]])

Map gst = core.newFridge([])
core.stepFridge(gst, [type: 'power', v: 150, t: 0L], bc, 0L)
core.stepFridge(gst, [type: 'tick'], bc, 30 * S)
core.resetAfterGap(gst)
check('a gap drops the open run unrecorded', [gst.runGood, gst.span], [false, null])

// ── Daily figures ──
check('percentile, nearest rank', [core.percentile([5, 1, 3, 2, 4], 0.5), core.percentile([5, 1, 3, 2, 4], 0.9), core.percentile([], 0.5)], [3G, 5G, null])
check('wilson 0 of 0 is null', core.wilson(0, 0), null)
check('wilson 12 of 100', core.wilson(12, 100), [7.0G, 19.8G])
check('wilson 0 of 50 starts at 0', core.wilson(0, 50)[0], 0.0G)
Map day = core.newDay(0L)
core.tally(day, [[e: 'good', t: 0L, offMs: 60 * S], [e: 'fail', t: 0L, offMs: 90 * S, relay: false], [e: 'good', t: 0L, offMs: 20 * MIN],
                 [e: 'runEnd', start: 0L, end: 6 * MIN, recovery: false], [e: 'runEnd', start: 0L, end: 50 * MIN, recovery: true],
                 [e: 'defrostEnd', start: 0L, end: 6.6 * MIN as long], [e: 'relay', value: 'off', t: 0L]], 2 * MIN)
Map row = core.dayRow(day, 24 * 60 * MIN)
check('a day row: counts', [row.good, row.failed, row.quick, row.quickFailed, row.relayTrips, row.defrosts], [2, 1, 2, 1, 1, 1])
check('a day row: recovery runs kept apart from runs', [row.runMedian, row.recoveryMax], [6.0G, 50.0G])
check('a day row: duty from run time', row.duty, 3.9G)
Map dday = core.newDay(0L)
core.tally(dday, [[e: 'opening', start: 0L, end: 30 * S, light: true], [e: 'opening', start: 0L, end: 60 * S, light: false]], 2 * MIN)
Map drow = core.dayRow(dday, 24 * 60 * MIN)
check('a day row: door openings, minutes open, by the light alone', [drow.doorOpens, drow.doorOpenMin, drow.doorLight], [2, 1.5G, 1])
Map w28 = core.window28([row, row])
check('28-day window: shares and interval', [w28.attempts, w28.failed, w28.failedShare, w28.quickFailedShare, w28.failedCi], [6, 2, 33.3G, 50.0G, core.wilson(2, 6)])

// ── Closing a day ──
TimeZone tz = TimeZone.getTimeZone('America/Toronto')
long at(String s) { Date.parse('yyyy-MM-dd HH:mm:ss', s, TimeZone.getTimeZone('America/Toronto')).time }
check('local midnight', core.localMidnight(at('2026-12-13 00:45:17'), tz), at('2026-12-13 00:00:00'))
check('local midnight across the DST change', core.localMidnight(at('2026-03-08 12:00:00'), tz), at('2026-03-08 00:00:00'))
// The night of the 0.2.0 update: the day closed at 00:07, the update moved the close to 00:45.
check('a day that began yesterday is due', core.dayDue([start: at('2026-12-12 17:52:00')], at('2026-12-13 00:07:44'), tz), true)
check('a day that began tonight is not due: a second close the same night does nothing',
      core.dayDue([start: at('2026-12-13 00:07:44')], at('2026-12-13 00:45:17'), tz), false)
check('the update moved the close before the night\'s time: the next close still finds the day due',
      core.dayDue([start: at('2026-12-12 17:52:00')], at('2026-12-13 01:00:00'), tz), true)
check('no day yet is not due', core.dayDue(null, at('2026-12-13 01:00:00'), tz), false)
check('a row is filed under the day before the close: the nightly close', core.dayLabel(at('2026-12-13 00:30:00'), tz), '2026-12-12')
check('a row is filed under the day before the close: a late close the next afternoon', core.dayLabel(at('2026-12-13 13:40:31'), tz), '2026-12-12')
check('a row is filed under the day before the close: a close missed two nights', core.dayLabel(at('2026-12-14 01:00:00'), tz), '2026-12-13')
check('a row is filed under the day before the close: the first of the month', core.dayLabel(at('2027-01-01 00:30:00'), tz), '2026-12-31')
Map early = [start: at('2026-12-13 00:07:44'), good: 1, failed: 0, quick: 0, quickFailed: 0, relayTrips: 0, defrosts: 0, duty: 99.6G,
             runMedian: 37.4G, runP90: 37.4G, runP99: 37.4G, recoveryMax: null, defrostMin: 6.5G, doorOpens: 2, doorOpenMin: 0.5G, doorLight: 1]
Map before = [start: at('2026-12-12 00:10:00'), good: 30]
Map openDay = core.newDay(at('2026-12-13 00:45:17'))
openDay.good = 3
Map fd = core.foldEarlyRow([before, early], openDay, tz)
check('an early row is folded back into the open day', [fd.folded, fd.ring, fd.day.start, fd.day.good, fd.day.doorOpens, fd.day.doorLight, fd.day.defrostMins],
      [true, [before], at('2026-12-13 00:07:44'), 4, 2, 1, [6.5G]])
check('folded: running and door time', [fd.day.runMs, fd.day.doorOpenMs], [2253000L * 996L / 1000L, 30000L])
check('folding twice does nothing', core.foldEarlyRow(fd.ring, fd.day, tz).folded, false)
check('a row from yesterday stays', core.foldEarlyRow([before], core.newDay(at('2026-12-13 00:10:00')), tz).folded, false)
check('an empty ring stays', core.foldEarlyRow([], openDay, tz).folded, false)

// ── Labelled windows of real history ──
// Expected alerts follow from the labels by the design's rules (§6.1): doorAjar for a door open
// past the limit, longRun for a run past it, relayTrip from relay off to on; nothing else.
// kitchen-doors-b: the light alone, from a plug that stopped reporting, then an unanswered refresh.
// kitchen-doors-b: the light reading came while a door was open, so it counts alone from the
// moment the last door closed (design §4.2).
long lightAloneFrom(Map fxt) { (long) Math.round((fxt.expect.findAll { it.type == 'door' }.last().closed as BigDecimal) * 1000) }

List<Map> expectedAlerts(String name, Map fxt, Map c) {
    List<Map> al = []
    fxt.expect.each { Map e ->
        if (e.type == 'door' && (e.closed - e.open) * 1000 >= c.ajarMs) {
            al << [name: 'doorAjar', on: true, at: (long) Math.round(e.open * 1000) + (c.ajarMs as long)]
            al << [name: 'doorAjar', on: false, at: (long) Math.round(e.closed * 1000)]
        }
        if (e.type == 'run' && e.start != null && ((e.end ?: fxt.length_s) - e.start) * 1000 >= c.longRunMs) {
            al << [name: 'longRun', on: true, at: (long) Math.round(e.start * 1000) + (c.longRunMs as long)]
            if (e.end != null) al << [name: 'longRun', on: false, at: (long) Math.round(e.end * 1000)]
        }
        if (e.type == 'relay') al << [name: 'relayTrip', on: e.value == 'off', at: (long) Math.round(e.at * 1000)]
    }
    if (name == 'kitchen-doors-b') al << [name: 'plugSilent', on: true, at: lightAloneFrom(fxt) + (c.ajarMs as long) + (c.refreshWaitMs as long)]
    return al.sort { it.at }
}

new File(here, 'fixtures').listFiles().findAll { it.name.endsWith('.json') }.sort { it.name }.each { File f ->
    String name = f.name - '.json'
    Map fxt = new JsonSlurper().parse(f) as Map
    Map c = cfg(fxt.fridge as String)
    List<Map> inputs = fxt.power.collect { [type: 'power', t: Math.round((it[0] as BigDecimal) * 1000), v: it[1]] }
    inputs += fxt.contact.collect { [type: 'contact', door: it[2], value: it[1], t: Math.round((it[0] as BigDecimal) * 1000)] }
    inputs += fxt.switch.collect { [type: 'switch', value: it[1], t: Math.round((it[0] as BigDecimal) * 1000), commanded: false] }
    List doorIds = fxt.fridge == 'kitchen' ? [0, 1, 2] : []
    long end = Math.round((fxt.length_s as BigDecimal) * 1000)
    List<Map> out = replay(inputs, c, end, doorIds)
    long first = inputs.findAll { it.type == 'power' }.collect { it.t as long }.min()
    Closure ms = { Object s -> s == null ? null : Math.round((s as BigDecimal) * 1000) }

    // Runs: a labelled start of null (running before the window) matches the first reading.
    List gotRuns = eff(out, 'good').collect { Map g ->
        Map e = eff(out, 'runEnd').find { it.start == g.t }
        [g.t == first ? null : g.t, e?.end]
    }
    List wantRuns = fxt.expect.findAll { it.type == 'run' }.collect { [ms(it.start) == first ? null : ms(it.start), ms(it.end)] }
    check("${name}: runs", gotRuns, wantRuns)
    check("${name}: failed starts", eff(out, 'fail').collect { [it.t, it.relay] },
          fxt.expect.findAll { it.type == 'fail' }.collect { [ms(it.start), it.relay] })
    check("${name}: defrosts", eff(out, 'defrost').collect { Map d -> [d.start, eff(out, 'defrostEnd').find { it.start == d.start }?.end] },
          fxt.expect.findAll { it.type == 'defrost' }.collect { [ms(it.start), ms(it.end)] })
    if (fxt.fridge == 'kitchen') {
        List doorFx = out.findAll { it.e == 'attr' && it.name == 'door' }.collect { [it.value, it.at] }
        // The door opens at its first evidence: a light read straight from idle can come up to 3 s
        // before the contact reports.
        List pws = inputs.findAll { it.type == 'power' }.sort { it.t }
        Closure firstLight = { long open ->
            int i = pws.findIndexOf { (it.t as long) >= open - 3000L && (it.t as long) <= open && core.bandOf(core.numOrNull(it.v), c) == 'light' }
            boolean fromIdle = i > 0 && core.bandOf(core.numOrNull(pws[i - 1].v), c) == 'idle'
            fromIdle ? (pws[i].t as long) : open
        }
        List wantDoor = fxt.expect.findAll { it.type == 'door' }.collectMany { [['open', firstLight(ms(it.open))], ['closed', ms(it.closed)]] }
        if (name == 'kitchen-doors-b') wantDoor << ['open', lightAloneFrom(fxt) + (c.settleMs as long)]   // the light alone, OR rule
        check("${name}: door from the contacts", doorFx, wantDoor)
    }
    check("${name}: alerts", eff(out, 'alert').findAll { !it.repeat }.collect { [it.name, it.on, it.at] },
          expectedAlerts(name, fxt, c).collect { [it.name, it.on, it.at] })
}

println "${passed} passed, ${failed} failed"
if (failed) System.exit(1)
