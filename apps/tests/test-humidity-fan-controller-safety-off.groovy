// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Humidity-Based Fan Controller: while smoke or CO lasts, a fan-off the switch did not act on is
// re-sent on a slow timer until the switch reports off; the maximum-run backstop survives a full
// scheduler pool (misfire ignore); inactive sensor names are escaped. Extracts the shipped
// functions and runs them with stubs.

File here = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
src = new File(here.parentFile, 'HumidityFanController.groovy').text
String extract(String head) {
    int a = src.indexOf(head)
    if (a < 0) { println "[FAIL] ${head} not found"; System.exit(2) }
    int b = head.startsWith('static String esc') ? src.indexOf('\n', a) - 2 : src.indexOf('\n}\n', a)
    return src.substring(a, b + 3)
}

passed = 0; failed = 0
void check(String name, boolean ok, Object detail) {
    if (ok) { passed++; println "[PASS] ${name}" } else { failed++; println "[FAIL] ${name}: ${detail}" }
}

body = extract('void verifyFanOff() {')
Map run(Map st, String switchState, boolean alarm) {
    List calls = []
    String stubs = '''
void checkVersion() {}
String verifyOutcome(String p, String c, String s) { p != c ? 'stale' : (s == c ? 'verified' : 'failed') }
void logDebug(String m) {}
void logInfo(String m) {}
void logWarn(String m) { calls << 'warn' }
void logError(String m) { calls << 'error' }
void sendNotification(String m) { calls << 'notify' }
boolean safetyAlarm() { alarm }
void runIn(Integer s, String h, Map o = [:]) { calls << "runIn:${s}:${h}:${o.misfire}".toString() }
void scheduleMaxFanRunTimer() { calls << 'maxRun' }
'''
    Binding bd = new Binding([calls: calls, state: st, alarm: alarm, switchVerificationTimeout: 30,
                              SAFETY_OFF_RESEND_SECONDS: 300,
                              fanSwitch: [currentValue: { String a -> switchState }, off: { calls << 'off' }, displayName: 'Fan']])
    new GroovyShell(bd).evaluate(body + stubs + 'verifyFanOff()')
    return [calls: calls, state: st]
}

Map r = run([pendingCommand: 'off', fanTurnedOnByApp: true], 'on', true)
check('smoke, first failed check: notify once, re-check in 5 min, no resend yet',
      r.calls.contains('notify') && !r.calls.contains('off') && r.calls.contains('runIn:300:verifyFanOff:ignore') && r.state.pendingCommand == 'off', r)
r = run([pendingCommand: 'off', fanTurnedOnByApp: true, safetyOffResends: 1], 'on', true)
check('smoke, still on 5 min later: resend off, no second notification, re-check',
      r.calls.count('off') == 1 && !r.calls.contains('notify') && r.calls.contains('runIn:300:verifyFanOff:ignore'), r)
r = run([pendingCommand: 'off', fanTurnedOnByApp: true, safetyOffResends: 7], 'on', true)
check('smoke, long outage: resend without a warning each time', r.calls.count('off') == 1 && !r.calls.contains('warn'), r)
r = run([pendingCommand: 'off', fanTurnedOnByApp: true, safetyOffResends: 4], 'off', true)
check('smoke, switch reports off: verified, chain stops',
      !r.calls.contains('off') && !r.calls.any { it.startsWith('runIn') } && r.state.pendingCommand == null && r.state.safetyOffResends == null, r)
r = run([pendingCommand: 'off', fanTurnedOnByApp: true, safetyOffResends: 4], 'on', false)
check('alarm cleared, fan still on: back to the maximum-run backstop, no resend',
      !r.calls.contains('off') && r.calls.contains('maxRun') && r.state.pendingCommand == null && !r.calls.contains('notify'), r)
r = run([pendingCommand: 'off', fanTurnedOnByApp: true], 'on', false)
check('no alarm: one notification and the maximum-run backstop, as before',
      r.calls.contains('notify') && r.calls.contains('maxRun') && !r.calls.contains('off'), r)

// Every arm of the maximum-run backstop keeps misfire ignore (lost on firmware up to 2.5.3.146 otherwise).
List arms = (src =~ /runIn\([^\n]*"maxFanRunTimeExpired"[^\n]*\)/).collect { it }
check('every maxFanRunTimeExpired runIn has misfire ignore', !arms.isEmpty() && arms.every { it.contains('misfire: "ignore"') }, arms)

// The first check of a fan-off starts the resend chain, so it keeps misfire ignore too.
String offBody = extract('private void turnOffFan() {')
check('turnOffFan arms verifyFanOff with misfire ignore', offBody.contains('runIn(switchVerificationTimeout as Integer, "verifyFanOff", [misfire: "ignore"])'), offBody)

def E = new GroovyShell().parse("import groovy.transform.CompileStatic\nclass E {\n" + extract('static String esc(') + "\n}\nreturn E").run()
check('inactive sensor names are escaped', E.esc("<i>Bath & 'shower'</i>") == '&lt;i&gt;Bath &amp; &#39;shower&#39;&lt;/i&gt;', E.esc("<i>"))
check('status uses the escaped names', src.contains('excluded.collect { esc(it) }') && !src.contains("excluded.join(', ')"), '')

println "\n${passed} passed, ${failed} failed"
System.exit(failed ? 1 : 0)
