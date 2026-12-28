// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for LogMonitor.groovy's notification incidents: fingerprint (what counts as
// the same line), incidentStep (notify, suppress, remind with a doubling delay), endIdle (last notice
// once repeats stop), budgetFull, holdText and digestText (the hourly budget and its summary). The static block
// between "Everything from here to "End of incidents"" and "// End of incidents" runs as shipped.
// Run: groovy apps/LogMonitor/tests/test-incidents.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
File dir = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '..')
String src = new File(dir, 'LogMonitor.groovy').text

int from = src.indexOf('// Everything from here to "End of incidents"')
int to = src.indexOf('// End of incidents', from)
assert from > 0 && to > from : 'incident block not found'
String block = src.substring(from, to).readLines().collect { it.replaceFirst(/^@Field /, '') }.join('\n')
def I = new GroovyShell().parse("import java.util.regex.Pattern\nclass I {\n${block}\n}\nreturn I").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

TimeZone utc = TimeZone.getTimeZone('UTC')
long MIN = 60000L
Map entry(String msg, Object id = 12, String level = 'error') { [type: 'dev', id: id, name: 'Dev', level: level, msg: msg] }

// --- fingerprint
String mme = 'groovy.lang.MissingMethodException: No signature of method: user_driver_x_Indoor_Air_2390.updateStatus() is applicable for argument types: (java.util.LinkedHashMap, java.util.LinkedHashMap) values: [[switch:on, ventilationStage:1], ...]'
t('argument values do not split an incident') {
    assert I.fingerprint('b', entry(mme)) == I.fingerprint('b', entry(mme.replace('ventilationStage:1', 'ventilationStage:2')))
}
t('numbers, hex and UUIDs are normalized, an exception line number is kept') {
    assert I.fingerprint('b', entry('timeout after 5012 ms, id 0x1F, token 3f2a1b4c-1234-4abc-9def-0123456789ab')) ==
           I.fingerprint('b', entry('timeout after 731 ms, id 0x2A, token 00000000-1111-4222-8333-444444444444'))
    assert I.fingerprint('b', entry('boom on line 123 (method poll)')) != I.fingerprint('b', entry('boom on line 456 (method poll)'))
    assert I.fingerprint('b', entry('boom on line 123 (method poll)')) == I.fingerprint('b', entry('boom on line 123  (method poll) '))
}
t('source, level and bridge separate incidents; the name does not') {
    String a = I.fingerprint('b', entry('x'))
    assert a != I.fingerprint('b', entry('x', 13))
    assert a != I.fingerprint('b', entry('x', 12, 'warn'))
    assert a != I.fingerprint('c', entry('x'))
    assert a == I.fingerprint('b', entry('x') + [name: 'Renamed'])
}

// --- the 2026-12-06 incident: the same error every 2 minutes, 173 times
t('173 repeats every 2 min send 3 notices and a last one') {
    Map inc = [:]
    long t0 = 1000L * MIN
    List<String> actions = []
    173.times { int i -> actions << I.incidentStep(inc, 'k', 3, t0 + i * 2 * MIN, 60 * MIN, 'text').action }
    assert actions.count { it == 'notify' } == 1
    assert actions.findIndexValues { it == 'remind' } == [30, 90]    // at 60 and 180 min
    assert actions.count { it == 'suppress' } == 170
    long last = t0 + 172 * 2 * MIN
    assert I.endIdle(inc, last + 29 * MIN, { 30 * MIN }).ended == []
    Map r = I.endIdle(inc, last + 30 * MIN, { 30 * MIN })
    assert r.ended.size() == 1 && r.ended[0].count == 173 && inc.isEmpty()
    assert I.endedText('all errors', r.ended[0], last + 30 * MIN, utc) ==~ /all errors: stopped after 173× from \d\d:\d\d to \d\d:\d\d: text/
}
t('the reminder delay doubles and stops at 24 h') {
    Map inc = [:]
    I.incidentStep(inc, 'k', 1, 0L, 60 * MIN, 'x')
    List<Long> gaps = []
    long t = 0L
    8.times {
        long due = inc.k.remindAt as long
        assert I.incidentStep(inc, 'k', 1, due - 1, 60 * MIN, 'x').action == 'suppress'
        assert I.incidentStep(inc, 'k', 1, due, 60 * MIN, 'x').action == 'remind'
        gaps << (due - t).intdiv(MIN); t = due
    }
    assert gaps == [60, 120, 240, 480, 960, 1440, 1440, 1440]
}
t('reminder text carries the count and the start time') {
    String s = I.reminderText('all errors', [count: 31, firstAt: 0L], '[home/dev/error] X: boom', 60 * MIN, utc)
    assert s == 'all errors: still happening, 31× since 00:00: [home/dev/error] X: boom'
}
t('the last notice keeps a long line whole, up to the summary limit') {
    String line = '[local/dev/error] Pushover (mock) test: groovy.lang.MissingMethodException: No signature of method: java.util.HashMap.available() is applicable for argument types: () values: [] on line 648 (method deviceNotification)'
    Map inc = [:]
    I.incidentStep(inc, 'k', 1, 0L, 60 * MIN, line)
    I.incidentStep(inc, 'k', 1, MIN, 60 * MIN, line)
    String s = I.endedText('Maison (Pro): all errors', I.endIdle(inc, 90 * MIN, { 30 * MIN }).ended[0], 90 * MIN, utc)
    assert s.endsWith('(method deviceNotification)')
    String huge = I.endedText('all errors', [count: 2, firstAt: 0L, lastAt: MIN, text: I.clip('x' * 5000, I.INCIDENT_TEXT_MAX)], 2 * MIN, utc)
    assert huge.length() <= I.SUMMARY_MAX
    assert I.reminderText('all errors', [count: 2, firstAt: 0L], 'x' * 5000, MIN, utc).length() <= I.SUMMARY_MAX
}
t('the first notice of a long line is cut to fit Pushover too; a short one is sent as it is') {
    String n = I.noticeText('all errors', 'x' * 5000)
    assert n.length() == I.SUMMARY_MAX && n.startsWith('all errors: xxx') && n.endsWith('…')
    assert I.noticeText('all errors', '[home/dev/error] X: boom') == 'all errors: [home/dev/error] X: boom'
}
t('a line seen once keeps no text, and the key stays short') {
    Map inc = [:]
    String line = 'x' * 3000
    I.incidentStep(inc, I.fingerprint('b', entry(line)), 1, 0L, 60 * MIN, line)
    String k = inc.keySet().first()
    assert inc[k].text == null && k.length() < 40
    I.incidentStep(inc, k, 1, MIN, 60 * MIN, line)
    assert inc[k].text.length() == I.INCIDENT_TEXT_MAX
}
t('messages that share a long beginning stay separate incidents') {
    String head = 'y' * 300
    assert I.fingerprint('b', entry(head + ' A')) != I.fingerprint('b', entry(head + ' B'))
}
t('a new incident past MAX_INCIDENTS pushes out the least recent one at once') {
    Map inc = [:]
    I.MAX_INCIDENTS.times { int i -> I.incidentStep(inc, "k${i}", 1, i * MIN, 60 * MIN, 'x') }
    I.incidentStep(inc, 'k0', 1, 100 * MIN, 60 * MIN, 'x')          // k0 repeats, so k1 is now the least recent
    I.incidentStep(inc, 'new', 1, 101 * MIN, 60 * MIN, 'x')
    assert inc.size() == I.MAX_INCIDENTS && inc.containsKey('new') && inc.containsKey('k0') && !inc.containsKey('k1')
}
t('the text is built only when it is kept, once, at the first repeat') {
    Map inc = [:]
    int built = 0
    Closure text = { built++; 'line' }
    I.incidentStep(inc, 'k', 1, 0L, 60 * MIN, text)
    assert built == 0
    I.incidentStep(inc, 'k', 1, MIN, 60 * MIN, text)
    I.incidentStep(inc, 'k', 1, 2 * MIN, 60 * MIN, text)
    assert built == 1 && inc.k.text == 'line'
}
t('a held-back line counts only for a filter that notifies with incidents') {
    assert I.limitedLineCounts([outputNotify: true, notifySettingsKey: 'n'])
    assert I.limitedLineCounts([outputNotify: true, notifySettingsKey: 'n', remindAfter: 30])
    assert !I.limitedLineCounts([outputNotify: true, notifySettingsKey: 'n', remindAfter: 0])
    assert !I.limitedLineCounts([outputNotify: false, notifySettingsKey: 'n'])
    assert !I.limitedLineCounts([outputNotify: true])
}
t('a reminder delay of 0 notifies every repeat and keeps no incident') {
    Map inc = [:]
    3.times { assert I.incidentStep(inc, 'k', 1, it * MIN, 0L, 'x').action == 'notify' }
    assert inc.isEmpty()
}

// --- endIdle
t('a line seen once is kept a day, so an hourly repeat joins it') {
    Map inc = [:]
    I.incidentStep(inc, 'k', 1, 0L, 60 * MIN, 'x')
    assert I.endIdle(inc, 23 * 60 * MIN, { 30 * MIN }).changed == false
    assert I.incidentStep(inc, 'k', 1, 60 * MIN, 60 * MIN, 'x').action == 'remind'
}
t('a slow repeat waits three mean intervals, not the quiet period') {
    Map inc = [k: [filterId: '1', firstAt: 0L, lastAt: 120 * MIN, count: 3]]   // every hour
    assert I.endIdle(inc, 120 * MIN + 179 * MIN, { 30 * MIN }).ended == []
    assert I.endIdle(inc, 120 * MIN + 180 * MIN, { 30 * MIN }).ended.size() == 1
}
t('a line seen once ends silently') {
    Map inc = [k: [filterId: '1', firstAt: 0L, lastAt: 0L, count: 1]]
    Map r = I.endIdle(inc, 25 * 60 * MIN, { 30 * MIN })
    assert r.ended == [] && r.changed && inc.isEmpty()
}
t('incidents of a deleted filter are dropped without a notice') {
    Map inc = [k: [filterId: '9', firstAt: 0L, lastAt: 0L, count: 5]]
    Map r = I.endIdle(inc, MIN, { null })
    assert r.ended == [] && inc.isEmpty()
}
t('past the cap the least recent incidents go') {
    Map inc = [:]
    60.times { int i -> inc["k${i}".toString()] = [filterId: '1', firstAt: i * 1L, lastAt: i * 1L, count: 1] }
    I.endIdle(inc, 100L, { 30 * MIN })
    assert inc.size() == I.MAX_INCIDENTS && !inc.containsKey('k0') && inc.containsKey('k59')
}

// --- budget and summary
t('the budget counts the last hour only, and 0 means no limit') {
    List<Long> sent = [0L, 10L * MIN, 20L * MIN]
    assert I.budgetFull(sent, 30L * MIN, 3)
    assert !I.budgetFull(sent, 60L * MIN, 3) && sent.size() == 2
    assert !I.budgetFull([0L] * 100, 1L, 0)
}
def held = { String label, List<String> texts ->
    Map h = [counts: new LinkedHashMap(), dropped: 0]
    texts.each { I.holdText(h, label, it) }
    return h
}
t('the summary counts identical notices and fits Pushover') {
    Map h = held('all errors', ['all errors: a', 'all errors: a', 'all errors: b'])
    assert h.counts == [a: 2, b: 1] && h.dropped == 0
    String s = I.digestText('all errors', h.counts, 2, 20)
    assert s == 'all errors: 5 notifications held back (over 20 an hour): 2× a | b'
    Map many = held('f', (1..200).collect { "f: line ${it} ".padRight(40, 'x') })
    assert I.digestText('f', many.counts, many.dropped, 20).length() <= I.SUMMARY_MAX
}
t('held texts stop at what a summary can show; the rest are only counted, repeats of a kept text still add up') {
    Map h = held('f', (1..200).collect { "f: line ${it} ".padRight(40, 'x') } + ['f: line 1 '.padRight(40, 'x')] * 3)
    int kept = (h.counts.keySet().sum { it.length() }) as int
    assert kept <= I.SUMMARY_MAX && h.counts.size() < 200
    assert h.counts.values().sum() + h.dropped == 203
    assert h.counts['line 1 '.padRight(37, 'x')] == 4
    assert I.digestText('f', h.counts, h.dropped, 20).startsWith('f: 203 notifications held back')
}

// --- main-page lines
t('only repeated incidents are listed, latest first') {
    Map inc = [a: [filterId: '1', firstAt: 0L, lastAt: 10 * MIN, count: 5, text: 'A'],
               b: [filterId: '1', firstAt: 0L, lastAt: 20 * MIN, count: 2, text: 'B'],
               c: [filterId: '1', firstAt: 0L, lastAt: 30 * MIN, count: 1, text: 'C']]
    List<String> lines = I.incidentLines(inc, [[id: 1, label: 'errs']], 30 * MIN, utc)
    assert lines == ['errs: 2× since 00:00, last 00:20: B', 'errs: 5× since 00:00, last 00:10: A']
}

t('a logged line is shown as text on the main page, not as markup') {
    Map inc = [a: [filterId: '1', firstAt: 0L, lastAt: 10 * MIN, count: 2, text: 'Dev: <img src=x onerror="alert(1)"> & \'q\'']]
    List<String> lines = I.incidentLines(inc, [[id: 1, label: 'errs']], 10 * MIN, utc)
    assert lines == ['errs: 2× since 00:00, last 00:10: Dev: &lt;img src=x onerror=&quot;alert(1)&quot;&gt; &amp; &#39;q&#39;']
}

println "\n${pass} passed, ${fail} failed"
if (fail) System.exit(1)
