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
             burstCount: 3, notCoolingMs: 3 * 60 * MIN, noDefrostMs: null, defrostLongMs: 15 * MIN, hasContacts: false]
    if (fridge == 'kitchen') c.putAll([tripLo: null, tripHi: null, hasContacts: true])
    c.putAll(over)
    return c
}

// Feeds inputs (each with t in ms) through stepFridge in time order, firing each wake time that
// falls before the next input, then ticking to endMs. Returns every effect with the time it was
// produced at.
List<Map> replay(List<Map> inputs, Map c, long endMs, List doorIds = []) {
    Map st = core.newFridge(doorIds)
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
Map w28 = core.window28([row, row])
check('28-day window: shares and interval', [w28.attempts, w28.failed, w28.failedShare, w28.quickFailedShare, w28.failedCi], [6, 2, 33.3G, 50.0G, core.wilson(2, 6)])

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
        List wantDoor = fxt.expect.findAll { it.type == 'door' }.collectMany { [['open', ms(it.open)], ['closed', ms(it.closed)]] }
        if (name == 'kitchen-doors-b') wantDoor << ['open', lightAloneFrom(fxt) + (c.settleMs as long)]   // the light alone, OR rule
        check("${name}: door from the contacts", doorFx, wantDoor)
    }
    check("${name}: alerts", eff(out, 'alert').findAll { !it.repeat }.collect { [it.name, it.on, it.at] },
          expectedAlerts(name, fxt, c).collect { [it.name, it.on, it.at] })
}

println "${passed} passed, ${failed} failed"
if (failed) System.exit(1)
