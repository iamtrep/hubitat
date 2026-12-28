// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for the pure decisions of ZigbeeRadioWatchdog.groovy: what a radio state
// reading means, when a new incident may open, the start-up grace and when an open incident is stale.
// Run: groovy apps/ZigbeeRadioWatchdog/tests/test-watchdog-core.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field String src = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '../ZigbeeRadioWatchdog.groovy').text

String extract(String name) {
    java.util.regex.Matcher m = src =~ /(?m)^static\s+[^\n(]*\b${name}\(/
    assert m.find() : "method not found: ${name}"
    int start = m.start()
    int open = src.indexOf('{', start); int depth = 0; int i = open
    for (; i < src.length(); i++) { char c = src.charAt(i); if (c == '{') depth++; else if (c == '}') { depth--; if (depth == 0) { i++; break } } }
    return src.substring(start, i)
}
String code = ['radioVerdict', 'mayOpenIncident', 'inBootGrace', 'isStaleIncident', 'partFileName'].collect { extract(it) }.join('\n')
def H = new GroovyShell().parse("class H {\n${code}\n}\nreturn H").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

// --- radioVerdict: the payload of /hub/zigbeeDetails/json ---
t('an online, healthy radio is online') { assert H.radioVerdict([enabled: true, networkState: 'ONLINE', healthy: true]) == 'online' }
t('healthy missing counts as healthy') { assert H.radioVerdict([networkState: 'ONLINE']) == 'online' }
t('online but unhealthy is offline') { assert H.radioVerdict([enabled: true, networkState: 'ONLINE', healthy: false]) == 'offline' }
t('an enabled radio that is not online is offline') { assert H.radioVerdict([enabled: true, networkState: 'OFFLINE', healthy: false]) == 'offline' }
t('no network state is offline') { assert H.radioVerdict([:]) == 'offline' }
// What the hub reports after Zigbee is turned off in its settings.
t('Zigbee turned off in settings is disabled, not offline') { assert H.radioVerdict([enabled: false, networkState: 'DISABLED', healthy: false]) == 'disabled' }
t('enabled false alone is disabled') { assert H.radioVerdict([enabled: false, networkState: 'OFFLINE']) == 'disabled' }
t('DISABLED alone is disabled') { assert H.radioVerdict([networkState: 'DISABLED']) == 'disabled' }

// --- mayOpenIncident: no new incident right after one that left the radio offline ---
long H6 = 6 * 3600000L
t('nothing pending: an incident may open') { assert H.mayOpenIncident(null, 1000L, H6) }
t('just after an exhausted escalation: no new incident') { assert !H.mayOpenIncident(1000L, 1000L + 600000L, H6) }
t('one ms before the gap: still no') { assert !H.mayOpenIncident(1000L, 1000L + H6 - 1, H6) }
t('once the gap has passed: yes') { assert H.mayOpenIncident(1000L, 1000L + H6, H6) }

// --- inBootGrace: no action on an offline reading until systemStart and for the grace after it ---
long M5 = 5 * 60000L
t('before systemStart: in grace') { assert H.inBootGrace(true, null, 1000L, M5) }
t('never booted since install, after systemStart: not in grace') { assert !H.inBootGrace(false, null, 1000L, M5) }
t('just after systemStart: in grace') { assert H.inBootGrace(false, 1000L, 1000L + M5 - 1, M5) }
t('grace over: not in grace') { assert !H.inBootGrace(false, 1000L, 1000L + M5, M5) }

// --- isStaleIncident: a timer from before a gap in checks does not measure the outage ---
long M10 = 10 * 60000L
t('checked recently: not stale') { assert !H.isStaleIncident('waitOffline', 1000L, 1000L + M10 - 1, M10) }
t('not checked for the threshold: stale') { assert H.isStaleIncident('radioReboot', 1000L, 1000L + M10, M10) }
t('never checked: stale') { assert H.isStaleIncident('waitOffline', null, 1000L, M10) }
t('the app\'s own hub reboot is never stale') { assert !H.isStaleIncident('hubReboot', 1000L, 1000L + 10 * M10, M10) }
t('after the app\'s hub reboot, a long gap is stale') { assert H.isStaleIncident('afterHubReboot', 1000L, 1000L + M10, M10) }

// --- partFileName: a capture whose file cannot be read back goes on in a part file, never over it ---
t('first part file') { assert H.partFileName('zigbee-incident-20261228-1200.txt', 3) == 'zigbee-incident-20261228-1200-part3.txt' }
t('final capture') { assert H.partFileName('zigbee-incident-X-final.txt', 2) == 'zigbee-incident-X-final-part2.txt' }
t('a part file that fails too gets a new part, not a nested one') { assert H.partFileName('zigbee-incident-X-part3.txt', 5) == 'zigbee-incident-X-part5.txt' }

println "\n${pass} passed, ${fail} failed, 0 warnings"
System.exit(fail ? 1 : 0)
