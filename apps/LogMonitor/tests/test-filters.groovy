// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for LogMonitor.groovy's filter matching and its loop-guard decisions:
// matchesFilter (include/exclude, compiled patterns cached), patternError (bad regex refused on save),
// patternTestLines (what a new pattern is timed on), warnDue (one warn per filter per hour),
// isOwnHubAddress and isLocalBridge (the id guards apply only to a bridge on the local hub, however it
// is addressed), notifyLoopLine (no notification for a notifier's line, here or on a peer hub) and
// ownAppLine (no output for this app's own lines, or a peer hub's Log Monitor's).
// Run: groovy apps/LogMonitor/tests/test-filters.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
File dir = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '..')
String src = new File(dir, 'LogMonitor.groovy').text

int from = src.indexOf('// Null when the pattern is blank or compiles')
int mf = src.indexOf('private static boolean matchesFilter')
int to = src.indexOf('\n}\n', mf) + 3
assert from > 0 && mf > from && to > mf : 'filter helpers not found'
String idFields = src.readLines().findAll { it =~ /^@Field static final .* (ID_SETS|MAX_ID_SETS|PATTERNS|MAX_PATTERNS)\b/ }.collect { it.replace('@Field ', '') }.join('\n')
assert idFields.readLines().size() == 4 : 'ID_SETS and PATTERNS fields not found'
def L = new GroovyShell().parse("import java.util.concurrent.ConcurrentHashMap\nimport java.util.regex.Pattern\nclass L {\n${idFields}\n${src.substring(from, to)}\n}\nreturn L").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

Map entry(String msg, String level = 'error', String type = 'dev', Object id = 12) { [type: type, level: level, msg: msg, id: id] }
Map filt(Map over = [:]) { [monitorDev: true, monitorApp: true, monitorSys: true, levels: ['error'], deviceIds: '', appIds: '', includePattern: '', excludePattern: ''] + over }

// --- matchesFilter
t('an excluded device id does not match; another device does') {
    Map f = filt(excludeDeviceIds: '12, 99')
    assert !L.matchesFilter(entry('boom'), f)
    assert L.matchesFilter(entry('boom', 'error', 'dev', 13), f)
}
t('a device id in both the include and the exclude list does not match') {
    Map f = filt(deviceIds: '12,13', excludeDeviceIds: '12')
    assert !L.matchesFilter(entry('boom'), f)
    assert L.matchesFilter(entry('boom', 'error', 'dev', 13), f)
}
t('an excluded app id does not match; another app does; one in both lists does not') {
    assert !L.matchesFilter(entry('boom', 'error', 'app', 42), filt(excludeAppIds: '42'))
    assert L.matchesFilter(entry('boom', 'error', 'app', 43), filt(excludeAppIds: '42'))
    assert !L.matchesFilter(entry('boom', 'error', 'app', 42), filt(appIds: '42', excludeAppIds: ' 42 '))
}
t('exclusions are per type: a device list leaves an app with the same id alone, and sys lines are unaffected') {
    Map f = filt(excludeDeviceIds: '12', excludeAppIds: '12')
    assert L.matchesFilter(entry('boom', 'error', 'sys', 12), f)
    assert L.matchesFilter(entry('boom', 'error', 'app', 12), filt(excludeDeviceIds: '12'))
}
t('id lists are parsed once per text; spaces and empty items are ignored') {
    Set a = L.idSet(' 1, ,2,,3 ')
    assert a == ['1', '2', '3'] as Set
    assert L.idSet(' 1, ,2,,3 ').is(a)
    assert L.idSet('').isEmpty() && L.idSet(null).isEmpty()
}
t('an excluded name drops dev and app lines whatever the message says; the message is not searched') {
    Map f = filt(excludeNames: '(?i)\\bzz|\\b(test|tester|probe|mock)\\b')
    ['zz Recorder', 'ZZ kid', 'test-hfc-fan', 'Cloud Relay Probe', 'Pushover (mock)'].each { String n ->
        assert !L.matchesFilter(entry('boom') + [name: n], f) : n
        assert !L.matchesFilter(entry('boom', 'error', 'app') + [name: n], f) : n
    }
    ['Kitchen Motion', 'Latest Contest', 'Jazz Lamp'].each { String n -> assert L.matchesFilter(entry('boom') + [name: n], f) : n }
    assert L.matchesFilter(entry('zz test failed') + [name: 'Kitchen Motion'], f)
}
t('a name exclusion leaves sys lines and lines without a name alone, and beats an id include list') {
    Map f = filt(excludeNames: 'zz')
    assert L.matchesFilter(entry('boom', 'error', 'sys') + [name: 'zz'], f)
    assert L.matchesFilter(entry('boom'), f)
    assert !L.matchesFilter(entry('boom') + [name: 'zz'], filt(excludeNames: 'zz', deviceIds: '12'))
}
t('a filter saved before name exclusion existed works, and a changed name pattern changes the slow-match key') {
    assert L.matchesFilter(entry('boom') + [name: 'zz'], filt())
    assert L.patternsOf(filt()) != L.patternsOf(filt(excludeNames: 'zz'))
}
t('include pattern matches anywhere in the message') {
    assert L.matchesFilter(entry('sensor went offline'), filt(includePattern: '(?i)OFFLINE'))
    assert !L.matchesFilter(entry('all good'), filt(includePattern: 'offline'))
}
t('exclude pattern drops a match, keeps the rest') {
    assert !L.matchesFilter(entry('heartbeat ok'), filt(excludePattern: 'heartbeat'))
    assert L.matchesFilter(entry('real failure'), filt(excludePattern: 'heartbeat'))
}
t('include and exclude together') {
    Map f = filt(includePattern: 'fail', excludePattern: 'retry')
    assert L.matchesFilter(entry('fail now'), f)
    assert !L.matchesFilter(entry('fail, will retry'), f)
}
t('level and type gates still apply') {
    assert !L.matchesFilter(entry('x', 'warn'), filt())
    assert !L.matchesFilter(entry('x', 'error', 'app'), filt(monitorApp: false))
}
t('an invalid pattern throws out of matchesFilter, which is why the caller catches per filter') {
    boolean threw = false
    try { L.matchesFilter(entry('abc'), filt(includePattern: '*x')) } catch (java.util.regex.PatternSyntaxException e) { threw = true }
    assert threw
}

// --- patternError
t('blank and valid patterns have no error') {
    assert L.patternError(null) == null
    assert L.patternError('') == null
    assert L.patternError('(?i)offline|battery') == null
}
t('invalid patterns are refused with a reason') {
    assert L.patternError('*error')
    assert L.patternError('(?i')
    assert L.patternError('[abc')
}

// --- warnDue
t('warn once per key per interval') {
    def m = new java.util.concurrent.ConcurrentHashMap<String, Long>()
    assert L.warnDue(m, '1:2', 1000L, 3600000L)
    assert !L.warnDue(m, '1:2', 2000L, 3600000L)
    assert L.warnDue(m, '1:3', 2000L, 3600000L)
    assert !L.warnDue(m, '1:2', 3600999L, 3600000L)
    assert L.warnDue(m, '1:2', 3601000L, 3600000L)
}

// --- isOwnHubAddress and isLocalBridge
String IP = '192.0.2.5'
t('blank, loopback, localhost and the IP of the hub name this hub, with or without a port or scheme') {
    ['', null, '  ', '127.0.0.1', '127.0.0.1:8080', 'localhost', 'LOCALHOST:80', '192.0.2.5', '192.0.2.5:8080', 'http://192.0.2.5/', ' 192.0.2.5 '].each {
        assert L.isOwnHubAddress(it, IP) : it
    }
}
t('another address, or a near miss of the own IP, is not this hub') {
    ['192.0.2.50', '192.0.2.10', '10.0.0.5:8080', 'hub.example'].each { assert !L.isOwnHubAddress(it, IP) : it }
    assert !L.isOwnHubAddress('192.0.2.5', null) && !L.isOwnHubAddress('192.0.2.5', '')
}
t('a bridge with a blank hubAddress or this hub address is local; one with another address is not') {
    List bridges = [[label: 'Local Hub', dni: 'logmon-bridge-0', hubAddress: ''], [label: 'Cottage', dni: 'logmon-bridge-1', hubAddress: '192.0.2.10'],
                    [label: 'Self by IP', dni: 'logmon-bridge-2', hubAddress: '192.0.2.5']]
    assert L.isLocalBridge(bridges, 'logmon-bridge-0', IP)
    assert !L.isLocalBridge(bridges, 'logmon-bridge-1', IP)
    assert L.isLocalBridge(bridges, 'logmon-bridge-2', IP)
}
t('missing hubAddress key is local; unknown bridge and empty list are not') {
    assert L.isLocalBridge([[label: 'L', dni: 'a']], 'a', IP)
    assert !L.isLocalBridge([[label: 'L', dni: 'a', hubAddress: '']], 'zzz', IP)
    assert !L.isLocalBridge([], 'a', IP)
    assert !L.isLocalBridge(null, 'a', IP)
}

// --- notifyLoopLine
t('on the local hub only the notification devices of this app are held back') {
    assert L.notifyLoopLine(entry('x', 'error', 'dev', 23), true, ['23'], null)
    assert !L.notifyLoopLine(entry('x', 'error', 'dev', 24), true, ['23'], null)
    assert !L.notifyLoopLine(entry('x', 'error', 'app', 23), true, ['23'], [apps: ['23'] as Set])
}
t('on a remote hub, its Log Monitor and the devices it notifies through are held back') {
    Map peer = [apps: ['233'] as Set, notifiers: ['23'] as Set]
    assert L.notifyLoopLine(entry('x', 'error', 'dev', 23), false, ['99'], peer)
    assert L.notifyLoopLine(entry('x', 'warn', 'app', 233), false, null, peer)
    assert !L.notifyLoopLine(entry('x', 'error', 'dev', 24), false, null, peer)
    assert !L.notifyLoopLine(entry('x', 'error', 'sys', 23), false, null, peer)
    assert !L.notifyLoopLine(entry('x', 'error', 'dev', 23), false, ['23'], null)   // own ids mean nothing there
}

// --- ownAppLine: lines no output may take (finding F4: a loop through the app's own log, any output)
t('own app lines on the local hub, and a peer Log Monitor on a remote hub, go to no output') {
    Map peer = [apps: ['233'] as Set, notifiers: ['23'] as Set]
    assert L.ownAppLine(entry('x', 'info', 'app', 77), true, '77', null)
    assert !L.ownAppLine(entry('x', 'info', 'app', 78), true, '77', null)
    assert !L.ownAppLine(entry('x', 'info', 'dev', 77), true, '77', null)
    assert L.ownAppLine(entry('x', 'info', 'app', 233), false, '77', peer)
    assert !L.ownAppLine(entry('x', 'info', 'app', 77), false, '77', peer)   // our id means nothing there
    assert !L.ownAppLine(entry('x', 'error', 'dev', 23), false, '77', peer)  // a peer's notifier: notifications only
    assert !L.ownAppLine(entry('x', 'info', 'app', 233), false, '77', null)  // peers not known yet
}

// --- compiled patterns and the save-time test lines
t('a pattern is compiled once per text and searches like =~ did') {
    L.PATTERNS.clear()
    Map f = filt(includePattern: '(?i)offline|battery')
    assert L.matchesFilter(entry('Battery low'), f) && !L.matchesFilter(entry('all fine'), f)
    assert L.PATTERNS.size() == 1 && L.compiledPattern('(?i)offline|battery').is(L.PATTERNS['(?i)offline|battery'])
}
t('a chars wrapper is applied to the message before each pattern') {
    List seen = []
    Map f = filt(includePattern: 'boom', excludePattern: 'bang')
    assert L.matchesFilter(entry('boom'), f, { String m -> seen << m; m })
    assert seen == ['boom', 'boom']
}
t('test lines are 250 characters: log-like text, and the literal characters of the pattern') {
    List<String> lines = L.patternTestLines('.*.*.*=x')
    assert lines.size() == 2 && lines.every { it.length() == 250 }
    assert lines[1].startsWith('=x =x ')
    assert L.patternTestLines('.*')[1].startsWith('a a ')
    assert L.patternTestLines('\\d+\\s')[1].startsWith('a a ')   // escapes give no literal
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
