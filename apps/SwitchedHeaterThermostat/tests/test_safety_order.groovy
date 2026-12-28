// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// safety-write-first: at the time limit, on a sensor fault and on frost the heaters are written
// before any notifier is called. Extracts limitTick, updateTemperature and sendDeferred from the
// shipped app and runs them with stubs that record the call order.

File here = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
String src = new File(here.parentFile, 'SwitchedHeaterThermostat.groovy').text
String extract(String src, String head) {
    int a = src.indexOf(head)
    int b = src.indexOf('\n}\n', a)
    if (a < 0 || b < a) { println "[FAIL] ${head} not found"; System.exit(2) }
    return src.substring(a, b + 3)
}
bodies = ['void limitTick() {', 'void updateTemperature() {', 'private void sendDeferred('].collect { extract(src, it) }.join('\n')

passed = 0; failed = 0
void check(String name, boolean ok, Object detail) {
    if (ok) { passed++; println "[PASS] ${name}" } else { failed++; println "[FAIL] ${name}: ${detail}" }
}

List run(String call, Map over) {
    List calls = []
    String stubs = '''
class DeviceWrapper {}
void checkVersion() {}
Long now() { 1000000L }
Long minuteMs() { 60000L }
Long minutesMs(Object m) { m == null ? null : (m as Long) * 60000L }
Object numOrNull(Object v) { v }
boolean overLimit(Long since, Long t, Long max) { true }
void logDebug(String m) {}
void applyLoads() { calls << 'applyLoads' }
void applyFaultSwitches() { calls << 'switches' }
void sendAlert(String m) { calls << 'alert' }
void setFault(String kind, boolean raised, String detail, String extra = "", List deferred = null) {
    if (deferred != null) deferred << kind else { calls << 'switches'; calls << 'alert' }
}
void evaluateRise() {}
Long limitFor(String id) { 1000L }
boolean isQuiet(Map m, Long t, Long l, Object h) { quietAll }
Object healthOf(Object d) { null }
BigDecimal aggregateTemp(List v, String how) { quietAll ? null : 20.0 }
Map faults() { [sensor: false] }
Object thermostatDevice() { null }
void noteQuiet(List names, boolean noTemp, List alerts) { if (noTemp) alerts << 'sensor' }
boolean noteFrost(BigDecimal temp, List alerts) { if (frostNow) { alerts << 'frost'; return true }; return false }
'''
    Binding bd = new Binding([calls: calls, state: [wanted: 'on', limitSince: 0L], restMinutes: 15, maxHeatMinutes: 60,
                              sensors: [], aggregate: 'average',
                              quietAll: false, frostNow: false] + over)
    new GroovyShell(bd).evaluate(bodies + stubs + call)
    return calls
}

List c = run('limitTick()', [:])
check('time limit: heaters before the alert', c.indexOf('applyLoads') >= 0 && c.indexOf('applyLoads') < c.indexOf('alert'), c)

c = run('updateTemperature()', [quietAll: true])
check('sensor fault: heaters before the alert', c.indexOf('applyLoads') >= 0 && c.indexOf('applyLoads') < c.indexOf('alert'), c)
check('sensor fault: heaters before the fault switches', c.indexOf('applyLoads') < c.indexOf('switches'), c)

c = run('updateTemperature()', [frostNow: true])
check('frost: heaters before the alert', c.indexOf('applyLoads') >= 0 && c.indexOf('applyLoads') < c.indexOf('alert'), c)

c = run('updateTemperature()', [:])
check('no change: no alert, no heater write', !c.contains('alert') && !c.contains('applyLoads'), c)

println "${passed} passed, ${failed} failed"
System.exit(failed ? 1 : 0)
