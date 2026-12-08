// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for LogMonitor.groovy's name alias list: the static block between
// "Everything from here to "End of name aliases"" and "// End of name aliases" runs as shipped
// (registering names up to the cap, placeholders for names that find it full, the day a log line last
// showed a name, the daily cleanup of names no longer on the hub), and entryView runs with the masking
// block, so a name past the cap is shown neither in the name field nor in the message.
// Run: groovy apps/LogMonitor/tests/test-aliases.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field String src = new File(new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '..'), 'LogMonitor.groovy').text

String block(String startMarker, String endMarker) {
    int a = src.indexOf(startMarker)
    int b = src.indexOf(endMarker, a)
    assert a > 0 && b > a : "${startMarker} not found"
    return src.substring(a, b).readLines().collect { it.replaceFirst(/^@Field /, '') }.join('\n')
}
String fn(String signature) {
    int a = src.indexOf(signature)
    assert a >= 0 : "${signature} not found"
    int eol = src.indexOf('\n', a)
    if (src.substring(a, eol).trim().endsWith('}')) return src.substring(a, eol + 1)
    int b = src.indexOf('\n}\n', a)
    return src.substring(a, b + 3)
}
String fieldLine(String name) {
    String l = src.readLines().find { it =~ /^@Field static final .* ${name}\b/ }
    assert l : "${name} not found"
    return l.replace('@Field ', '')
}

String host = """
import java.util.regex.Matcher
import java.util.regex.Pattern
import java.util.concurrent.ConcurrentHashMap
class H {
${block('// Masking\n', '// End of masking')}
${block('// Everything from here to "End of name aliases"', '// End of name aliases')}
${fieldLine('NAME_ORDER')}
    Map app = [id: 7]
    long clock = 86400000L * 20000
    long now() { clock }
    String bridgeLabelForDni(String dni) { 'Cottage' }
${fn('static int epochDay(')}
${fn('private List<String> nameOrder(')}
${fn('private Map entryView(')}
}
return H
"""
Class H = new GroovyShell().parse(host).run()
Map rt(Map aliases = [:]) { [aliases: new LinkedHashMap(aliases), seen: new HashMap(), salt: 'salt-1', seed: [:]] }
def newHost = { H.NAME_ORDER.clear(); H.newInstance() }

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

// --- the cap
t('names register up to MAX_NAMES; past it the list stays full and says so') {
    Map r = rt()
    assert H.registerNames(r, (1..H.MAX_NAMES).collect { "Device ${it}".toString() })
    assert r.aliases.size() == H.MAX_NAMES && !r.namesFull
    assert !H.registerNames(r, ['One More'])
    assert r.aliases.size() == H.MAX_NAMES && r.namesFull
}
t('a name past the cap gets a stable placeholder, never itself; known names keep their alias') {
    Map extra = [:]
    String p = H.shownName([:], 'Kitchen Light', 'salt-1', extra)
    assert p ==~ /name-[0-9a-f]{8}/ && extra == ['Kitchen Light': p]
    assert H.placeholderAlias('Kitchen Light', 'salt-1') == p
    assert H.placeholderAlias('Kitchen Light', 'salt-2') != p
    assert H.shownName(['Kitchen Light': 'amber-otter'], 'Kitchen Light', 'salt-1', [:]) == 'amber-otter'
    assert H.shownName(['Home': 'Home'], 'Home', 'salt-1', [:]) == 'Home'
}

// --- entryView with hidePrivate
Map entry = [type: 'dev', id: 12, name: 'Kitchen Light', level: 'error', msg: 'Kitchen Light failed; Porch Lamp is fine']
t('with room on the list, the name and the bridge get aliases, in the fields and in the message') {
    def h = newHost(); Map r = rt(['Porch Lamp': 'calm-otter'])
    Map v = h.entryView(entry, 'b', true, [:], r)
    String a = r.aliases['Kitchen Light']
    assert a ==~ /[a-z]+-[a-z]+/ && v.name == a && v.bridge == r.aliases['Cottage']
    assert v.msg == "${a} failed; calm-otter is fine".toString()
    assert r.seen['Kitchen Light'] == H.epochDay(h.clock) && r.seen['Cottage'] == H.epochDay(h.clock)
}
t('with the list full, the name is replaced by its placeholder in the name field and in the message') {
    def h = newHost()
    Map full = [:]
    (1..H.MAX_NAMES - 1).each { full["Device ${it}".toString()] = "alias-${it}".toString() }
    full['Porch Lamp'] = 'calm-otter'
    Map r = rt(full)
    Map v = h.entryView(entry, 'b', true, [:], r)
    String p = H.placeholderAlias('Kitchen Light', 'salt-1')
    assert !r.aliases.containsKey('Kitchen Light') && r.namesFull
    assert v.name == p && !v.msg.contains('Kitchen Light') && v.msg == "${p} failed; calm-otter is fine".toString()
    assert v.bridge == H.placeholderAlias('Cottage', 'salt-1')
}

// --- last seen, and the daily cleanup
t('a name is marked seen once a day') {
    Map seen = [:]
    assert H.markSeen(seen, 'A', 100) && !H.markSeen(seen, 'A', 100) && H.markSeen(seen, 'A', 101)
    assert !H.markSeen(seen, '', 100) && !H.markSeen(seen, null, 100)
}
t('a read completes once base, devices and apps of the same round arrived; another round starts over') {
    Map s = [:]
    assert !H.seedPart(s, 'r1', 'base', ['Home'])
    assert !H.seedPart(s, 'r1', 'devices', ['Kitchen Light'])
    assert !H.seedPart(s, 'r2', 'apps', ['Rule 1'])           // a later read: r1 is dropped
    assert !H.seedPart(s, 'r2', 'base', ['Home'])
    assert H.seedPart(s, 'r2', 'devices', ['Porch Lamp', null])
    assert s.names == ['Rule 1', 'Home', 'Porch Lamp'] as Set
}
t('the cleanup keeps names on the hub and names a line showed recently, drops a renamed device old name') {
    Map aliases = ['On Hub': 'a-a', 'Remote Seen': 'b-b', 'Old Name': 'c-c', 'Never Seen': 'd-d']
    Map seen = ['Remote Seen': 990, 'Old Name': 960, 'On Hub': 900]
    int dropped = H.pruneNames(aliases, seen, ['On Hub'] as Set, 1000)
    assert dropped == 2 && aliases.keySet() == ['On Hub', 'Remote Seen'] as Set
    assert seen.keySet() == ['On Hub', 'Remote Seen'] as Set
}
t('a name seen exactly NAME_KEEP_DAYS ago is kept; a day more and it goes') {
    Map aliases = ['A': 'a-a', 'B': 'b-b']
    H.pruneNames(aliases, ['A': 1000 - H.NAME_KEEP_DAYS, 'B': 999 - H.NAME_KEEP_DAYS], [] as Set, 1000)
    assert aliases.keySet() == ['A'] as Set
}
t('a dropped name that logs again gets the same alias back when nothing took it') {
    Map r = rt()
    H.registerNames(r, ['Old Name'])
    String first = r.aliases['Old Name']
    H.pruneNames(r.aliases, r.seen, [] as Set, 1000)
    assert r.aliases.isEmpty()
    H.registerNames(r, ['Old Name'])
    assert r.aliases['Old Name'] == first
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
