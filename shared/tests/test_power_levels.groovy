// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit tests for shared/power-levels.groovy, run against the shared source.
//   groovy shared/tests/test_power_levels.groovy

here = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
passed = 0; failed = 0
void check(String name, Object got, Object want) {
    if (got == want || (got instanceof Number && want instanceof Number && (got as BigDecimal) == (want as BigDecimal))) {
        passed++; println "[PASS] ${name}"
    } else { failed++; println "[FAIL] ${name}: expected ${want}, got ${got}" }
}
// The block's @CompileStatic needs the import its header names; same line keeps line numbers.
Script s = new GroovyShell().parse('import groovy.transform.CompileStatic; ' + new File(here.parentFile, "power-levels.groovy").text)

List<Map> states = [[name: 'idle', from: 0G], [name: 'light', from: 25G], [name: 'running', from: 100G]]
Map cfg = [states: states, ceiling: 800G, hyst: 5G, settleMs: 20000L, unknownMs: 120000L]

check("numOrNull reads a number", s.numOrNull(12), 12G)
check("numOrNull reads a numeric string", s.numOrNull(" 39.9 "), 39.9G)
check("numOrNull gives null for text", s.numOrNull("n/a"), null)

Map held = [v: 40G, t: 1000L]
check("a repeat reading keeps its hold time", s.takeReading(held, 40G, 9000L), held)
check("a new reading starts a new hold", s.takeReading(held, 41G, 9000L), [v: 41G, t: 9000L])
check("the first reading starts a hold", s.takeReading(null, 5G, 7L), [v: 5G, t: 7L])

check("a reading in a band classifies to it", s.classify(40G, states, 800G, 5G, null), 'light')
check("above the ceiling is null", s.classify(950G, states, 800G, 5G, 'idle'), null)
check("inside the hysteresis keeps the current band", s.classify(97G, states, 800G, 5G, 'running'), 'running')
check("past the hysteresis leaves it", s.classify(94G, states, 800G, 5G, 'running'), 'light')

check("no reading: no change, no wake", s.stepState('idle', null, cfg, 0L), [cur: 'idle', wakeAt: null])
check("not yet settled: wake at the settle time", s.stepState('idle', [v: 40G, t: 0L], cfg, 5000L), [cur: 'idle', wakeAt: 20000L])
check("settled: the new band", s.stepState('idle', [v: 40G, t: 0L], cfg, 20000L), [cur: 'light', wakeAt: null])
check("a surge waits the unknown time", s.stepState('idle', [v: 950G, t: 0L], cfg, 20000L), [cur: 'idle', wakeAt: 120000L])
check("a surge that holds is unknown", s.stepState('idle', [v: 950G, t: 0L], cfg, 120000L), [cur: 'unknown', wakeAt: null])

println "${passed} passed, ${failed} failed"
if (failed) System.exit(1)
