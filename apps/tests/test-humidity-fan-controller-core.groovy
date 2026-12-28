// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Core unit tests for Humidity-Based Fan Controller. Parses the block between the
// "Core (pure)" and "End core" markers of the shipped app file and runs it, so the
// tests bind to shipped code. Run under the pinned Groovy 2.4.21 jar:
//   java -cp groovy-all-2.4.21.jar groovy.ui.GroovyMain <this file>

File here = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
String src = new File(here.parentFile, 'HumidityFanController.groovy').text
int a = src.indexOf('// ── Core (pure)'), b = src.indexOf('// ── End core')
if (a < 0 || b < a) { println '[FAIL] core markers not found'; System.exit(2) }
core = new GroovyShell().parse('import groovy.transform.CompileStatic; ' + src.substring(a, b))   // the core's @CompileStatic needs the file's import; same line keeps line numbers

passed = 0; failed = 0   // binding variables: script methods can't see typed locals
void check(String name, Object got, Object want) {
    if (got == want) { passed++; println "[PASS] ${name}" }
    else { failed++; println "[FAIL] ${name}: expected ${want}, got ${got}" }
}

GAP = 300000L
// fanOffAction(physical, wanted, high, restricted, lastReassertAt, now, gap)
check('digital off while high and wanted: reassert', core.fanOffAction(false, true, true, false, null, 1000L, GAP), 'reassert')
check('physical off is always honored', core.fanOffAction(true, true, true, false, null, 1000L, GAP), 'release')
check('physical off honored even within the gap', core.fanOffAction(true, true, true, false, 900L, 1000L, GAP), 'release')
check('not wanted (a human turned it off earlier): release', core.fanOffAction(false, false, true, false, null, 1000L, GAP), 'release')
check('humidity not high: release', core.fanOffAction(false, true, false, false, null, 1000L, GAP), 'release')
check('restricted: release', core.fanOffAction(false, true, true, true, null, 1000L, GAP), 'release')
check('second off within the gap: throttled', core.fanOffAction(false, true, true, false, 0L, GAP - 1L, GAP), 'throttled')
check('off at the gap: reassert again', core.fanOffAction(false, true, true, false, 0L, GAP, GAP), 'reassert')
check('off after the gap: reassert again', core.fanOffAction(false, true, true, false, 0L, GAP + 60000L, GAP), 'reassert')
check('restricted wins over the gap', core.fanOffAction(false, true, true, true, 0L, 1000L, GAP), 'release')

// verifyOutcome(pendingCommand, command, switchState)
check('verify on: switch on', core.verifyOutcome('on', 'on', 'on'), 'verified')
check('verify on: switch off', core.verifyOutcome('on', 'on', 'off'), 'failed')
check('verify on after the app turned the fan off: stale', core.verifyOutcome('off', 'on', 'off'), 'stale')
check('verify on after the switch event cleared it: stale', core.verifyOutcome(null, 'on', 'off'), 'stale')
check('verify off: switch off', core.verifyOutcome('off', 'off', 'off'), 'verified')
check('verify off: switch on', core.verifyOutcome('off', 'off', 'on'), 'failed')
check('verify off after the app turned the fan on: stale', core.verifyOutcome('on', 'off', 'on'), 'stale')

// appendSample(samples, now, value, maxWindowMs, cap): prune by age, append, keep the newest cap
check('append to an empty buffer', core.appendSample([], 1000L, 50.0G, 60000L, 10), [[1000L, 50.0G]])
check('samples older than the window are dropped', core.appendSample([[0L, 40.0G], [50000L, 45.0G]], 70000L, 50.0G, 60000L, 10), [[50000L, 45.0G], [70000L, 50.0G]])
check('a sample exactly at the window edge stays', core.appendSample([[10000L, 40.0G]], 70000L, 50.0G, 60000L, 10), [[10000L, 40.0G], [70000L, 50.0G]])
check('the cap keeps the newest', core.appendSample([[1L, 1.0G], [2L, 2.0G], [3L, 3.0G]], 4L, 4.0G, 60000L, 2), [[3L, 3.0G], [4L, 4.0G]])

// computeFastClimb(samples, now, slopeThresh %RH/min, burstCount, burstWin s, slopeWin s)
C = [[0L, 40.0G], [20000L, 45.0G], [40000L, 50.0G]]          // +10 %RH over 40 s = 15 %RH/min
check('burst and slope over the threshold: fast climb', core.computeFastClimb(C, 40000L, 14.9G, 3, 60, 120), true)
check('slope just under the threshold: no', core.computeFastClimb(C, 40000L, 15.1G, 3, 60, 120), false)
check('too few samples for the burst: no', core.computeFastClimb(C, 40000L, 2.5G, 4, 60, 120), false)
check('first sample out of the burst window: no', core.computeFastClimb(C, 61000L, 2.5G, 3, 60, 120), false)
check('a fall is never a climb', core.computeFastClimb([[0L, 50.0G], [20000L, 45.0G], [40000L, 40.0G]], 40000L, 2.5G, 3, 60, 120), false)
check('slope threshold 0 disables', core.computeFastClimb(C, 40000L, 0.0G, 3, 60, 120), false)
check('burst count under 2 disables', core.computeFastClimb(C, 40000L, 2.5G, 1, 60, 120), false)
check('samples at one instant: no', core.computeFastClimb([[0L, 40.0G], [0L, 45.0G], [0L, 50.0G]], 0L, 2.5G, 3, 60, 120), false)

// computeDewPoint(%RH, °C): Magnus, a 17.67, b 243.5
check('dew point 50 %RH at 20 °C', core.computeDewPoint(50.0G, 20.0G), 9.27G)
check('dew point 80 %RH at 22 °C', core.computeDewPoint(80.0G, 22.0G), 18.39G)
check('dew point at saturation is the temperature', core.computeDewPoint(100.0G, 25.0G), 25.00G)
check('dew point below freezing', core.computeDewPoint(30.0G, -5.0G), -19.92G)
check('dew point: RH 0 is invalid', core.computeDewPoint(0.0G, 20.0G), null)
check('dew point: RH over 100 is invalid', core.computeDewPoint(100.1G, 20.0G), null)
check('dew point: no temperature', core.computeDewPoint(50.0G, null), null)

// excessiveRise(samples, threshold): samples are [ms, %RH]
S = [[0L, 45.0G], [1000L, 70.0G]]
check('rise at the threshold: the rise', core.excessiveRise(S, 25.0G), 25.0G)
check('rise below the threshold: null', core.excessiveRise(S, 25.1G), null)
check('only the last two samples count', core.excessiveRise([[0L, 20.0G]] + S, 30.0G), null)
check('a fall is never excessive', core.excessiveRise([[0L, 70.0G], [1000L, 45.0G]], 1.0G), null)
check('threshold 0 disables', core.excessiveRise(S, 0.0G), null)
check('null threshold disables', core.excessiveRise(S, null), null)
check('one sample: null', core.excessiveRise([[0L, 45.0G]], 1.0G), null)
check('no samples: null', core.excessiveRise([], 1.0G), null)
check('integer readings', core.excessiveRise([[0L, 40], [1000L, 65]], 25.0G), 25.0G)

// restartsMaxRunWindow(appFan, high): a failed off leaves the app's fan with humidity NORMAL
check('app fan, humidity high: window restarts', core.restartsMaxRunWindow(true, true), true)
check('app fan, humidity normal (failed off): window is not restarted', core.restartsMaxRunWindow(true, false), false)
check('not the app fan: no restart', core.restartsMaxRunWindow(false, true), false)

// humidityFresh(recordedMs, changedMs, nowMs, timeoutMs)
H = 3600000L
check('humidity changed within the timeout: fresh', core.humidityFresh(null, 10000L, H, H), true)
check('humidity unchanged past the timeout, no record: stale', core.humidityFresh(null, 0L, H, H), false)
check('a repeat within the timeout keeps an unchanged value fresh', core.humidityFresh(H - 1000L, 0L, H, H), true)
check('an old record does not hide a recent change', core.humidityFresh(0L, H - 1000L, H, H), true)
check('neither within the timeout: stale', core.humidityFresh(500L, 0L, H + 1000L, H), false)
check('no humidity ever: stale', core.humidityFresh(null, null, H, H), false)

// lastHumidityReport(recordedMs, changedMs): the later of the two
check('no record: the last change', core.lastHumidityReport(null, 5L), 5L)
check('a later repeat wins', core.lastHumidityReport(9L, 5L), 9L)
check('a later change wins', core.lastHumidityReport(3L, 5L), 5L)
check('neither: null', core.lastHumidityReport(null, null), null)
check('fresh exactly at the timeout edge is stale', core.humidityFresh(0L, null, H, H), false)

// medianOf
check('median of none: null', core.medianOf([]), null)
check('median of one', core.medianOf([47.0G]), 47.0G)
check('median of two is their mean', core.medianOf([74.7G, 47.0G]), 60.85G)
check('median of three ignores order', core.medianOf([80G, 46G, 49G]), 49G)

// toCelsius(temp, hub scale): the dew-point formula takes °C
check('°C hub: unchanged', core.toCelsius(21.5G, 'C'), 21.5G)
check('°F hub: 212 °F is 100 °C', core.toCelsius(212G, 'F'), 100G)
check('°F hub: 68 °F is 20 °C', core.toCelsius(68G, 'F'), 20G)
check('°F hub: dew point of 50 %RH at 68 °F matches 20 °C', core.computeDewPoint(50.0G, core.toCelsius(68.0G, 'F')), 9.27G)
check('no temperature: null', core.toCelsius(null, 'F'), null)

println "\n${passed} passed, ${failed} failed"
System.exit(failed ? 1 : 0)
