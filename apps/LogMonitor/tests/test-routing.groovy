// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for LogMonitor.groovy's processLogEntry: which filters a line goes to, and
// what happens to a line held back by dedupe or the per-minute limit, a filter whose patterns are slow
// (recorded, then matched with a time limit), and the app's own lines from a bridge that names this hub
// by address. The shipped processLogEntry, matchesFilter, timedChars, isDuplicate, isRateLimited and
// limitedLineCounts run in a small host class; the work queue is a stub, so the test checks what is
// queued, not the outputs.
// Run: groovy apps/LogMonitor/tests/test-routing.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field String src = new File(new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '..'), 'LogMonitor.groovy').text

// A whole method, from its signature to the closing brace at the start of a line, or one line.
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern
class H {
${['CODE_VERSION', 'VERSION_CHECKED', 'PATTERN_WARNED', 'PATTERN_WARN_INTERVAL_MS', 'LIMITED',
   'RECENT_EVENTS', 'EVENTS_THIS_MINUTE', 'MAX_DEDUPE_HISTORY', 'ID_SETS', 'MAX_ID_SETS', 'PATTERNS', 'MAX_PATTERNS',
   'SLOW_PATTERNS', 'SLOW_MATCH_MS', 'MATCH_LIMIT_MS', 'REGEX_TIMEOUT'].collect { fieldLine(it) }.join('\n')}
    Map app = [id: 7]
    Map state = [:]
    Map location = [hub: [localIP: '192.0.2.5']]
    long clock = 1000000L
    long step = 0L             // added to the clock at each now(), to make matching look slow
    List<Map> queued = []
    List<String> warns = []
    long now() { clock += step; clock }
    void logWarn(String m) { warns << m }
    void logDebug(String m) {}
    void migrateFilters() {}
    void checkVersion() {}
    void queueWork(Map item) { queued << item }
    Map peers = [:]            // bridge dni -> [apps:, notifiers:], as peersFor gives it
    Map peersFor(String dni) { peers[dni] as Map }
    void drain() {}
${fn('private String filterKey(')}
${fn('static boolean isOwnHubAddress(')}
${fn('static boolean isLocalBridge(')}
${fn('static boolean ownAppLine(')}
${fn('static int perMinuteLimit(')}
${fn('static Pattern compiledPattern(')}
${fn('static String patternsOf(')}
${fn('private CharSequence timedChars(')}
${fn('static boolean warnDue(')}
${fn('static Set<String> idSet(')}
${fn('private static boolean matchesFilter(')}
${fn('private boolean isDuplicate(')}
${fn('private boolean isRateLimited(')}
${fn('static int remindMinutes(')}
${fn('static boolean limitedLineCounts(')}
${fn('void processLogEntry(')}
}
return H
"""
Class H = new GroovyShell().parse(host).run()
def newHost = { List<Map> filters ->
    [H.VERSION_CHECKED, H.PATTERN_WARNED, H.LIMITED, H.RECENT_EVENTS, H.EVENTS_THIS_MINUTE, H.SLOW_PATTERNS]*.clear()
    def h = H.newInstance()
    h.state = [version: H.CODE_VERSION, bridges: [[dni: 'b']], filters: filters]
    return h
}
Map filter(Map extra = [:]) {
    [id: 1, label: 'all errors', monitorDev: true, monitorApp: true, monitorSys: true, levels: ['error'],
     dedupeWindow: 5, maxPerMinute: 3, outputNotify: true, notifySettingsKey: 'notify_1'] + extra
}
Map line(String msg) { [type: 'dev', id: 12, name: 'Dev', level: 'error', msg: msg] }

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

t('a line under the limit goes to the filter, not marked limited') {
    def h = newHost([filter()])
    h.processLogEntry('b', line('boom'))
    assert h.queued.size() == 1 && h.queued[0].filterIds == [1] && h.queued[0].limitedIds == []
}
t('with incidents, a storm of one line past the limit still reaches its incident, marked limited') {
    def h = newHost([filter()])
    5.times { h.clock += 6000; h.processLogEntry('b', line("storm ${it}")) }
    assert h.queued.size() == 5
    assert h.queued.take(3).every { it.limitedIds == [] }
    assert h.queued.drop(3).every { it.limitedIds == [1] && it.filterIds == [1] }
}
t('a new line during the storm is queued too, so it can open its own incident') {
    def h = newHost([filter()])
    4.times { h.clock += 6000; h.processLogEntry('b', line("storm ${it}")) }
    h.processLogEntry('b', line('a different fault'))
    assert h.queued.last().entry.msg == 'a different fault' && h.queued.last().filterIds == [1]
}
t('a duplicate inside the dedupe window is counted and still reaches its incident') {
    def h = newHost([filter()])
    h.processLogEntry('b', line('same'))
    h.processLogEntry('b', line('same'))
    assert h.queued.size() == 2 && h.queued[1].limitedIds == [1]
    assert H.LIMITED['7:1'] == 1L
}
t('without incidents (reminder 0) or without notification, a limited line is dropped and counted') {
    [filter(remindAfter: 0), filter(outputNotify: false)].each { Map f ->
        def h = newHost([f])
        5.times { h.clock += 6000; h.processLogEntry('b', line("storm ${it}")) }
        assert h.queued.size() == 3
        assert H.LIMITED['7:1'] == 2L
    }
}
t('a line limited in one filter still goes whole to another') {
    def h = newHost([filter(), filter(id: 2, label: 'file', outputNotify: false, maxPerMinute: 30)])
    5.times { h.clock += 6000; h.processLogEntry('b', line("storm ${it}")) }
    assert h.queued.size() == 5
    assert h.queued.last().filterIds == [1, 2] && h.queued.last().limitedIds == [1]
}
t('a line no filter matches queues nothing and counts nothing') {
    def h = newHost([filter()])
    h.processLogEntry('b', line('boom') + [level: 'info'])
    assert h.queued.isEmpty() && H.LIMITED.isEmpty()
}

// --- slow patterns (finding 6): the clock moves at each now(), so a match looks as slow as wanted
t('a filter whose patterns take SLOW_MATCH_MS on a line is recorded, and its next lines still match') {
    def h = newHost([filter(includePattern: 'boom')])
    h.step = 120L                     // the second now() around the match reads 120 ms later
    h.processLogEntry('b', line('boom'))
    assert H.SLOW_PATTERNS['7:1'].ms >= H.SLOW_MATCH_MS && h.warns.any { it.contains('took') }
    h.step = 0L; h.clock += 6000
    h.processLogEntry('b', line('boom again'))
    assert h.queued.size() == 2 && h.queued[1].filterIds == [1]
}
t('a filter without patterns is never recorded as slow') {
    def h = newHost([filter()])
    h.step = 60L
    h.processLogEntry('b', line('boom'))
    assert H.SLOW_PATTERNS.isEmpty() && h.queued.size() == 1
}
t('under the time limit, a line that runs out of time is skipped and counted; the next filter still runs') {
    def h = newHost([filter(includePattern: 'boom'), filter(id: 2, label: 'plain', outputNotify: false)])
    H.SLOW_PATTERNS['7:1'] = [patterns: H.patternsOf(filter(includePattern: 'boom')), ms: 300L, timeouts: 0L]
    h.step = 300L                     // past MATCH_LIMIT_MS at the first clock check inside the match
    h.processLogEntry('b', line('x' * 5000 + ' boom'))
    assert H.SLOW_PATTERNS['7:1'].timeouts == 1L
    assert h.queued.size() == 1 && h.queued[0].filterIds == [2]
}
t('editing the patterns drops the slow record') {
    def h = newHost([filter(includePattern: 'boom|bang')])
    H.SLOW_PATTERNS['7:1'] = [patterns: H.patternsOf(filter(includePattern: 'boom')), ms: 300L, timeouts: 0L]
    h.processLogEntry('b', line('bang'))
    assert !H.SLOW_PATTERNS.containsKey('7:1') && h.queued.size() == 1
}
t('the app ignores its own lines from a bridge that names this hub by its own IP or loopback') {
    def h = newHost([filter() + [monitorApp: true]])
    h.state.bridges = [[dni: 'b', hubAddress: '192.0.2.5:8080'], [dni: 'r', hubAddress: '192.0.2.9']]
    Map own = [type: 'app', id: 7, name: 'Log Monitor', level: 'error', msg: 'x']
    h.processLogEntry('b', own)
    assert h.queued.isEmpty()
    h.processLogEntry('r', own)       // app 7 on another hub is another app
    assert h.queued.size() == 1
}

t('lines from a Log Monitor on a remote hub go to no output; its other apps still do') {
    def h = newHost([filter() + [monitorApp: true]])
    h.state.bridges = [[dni: 'r', hubAddress: '192.0.2.9']]
    h.peers = [r: [apps: ['233'] as Set, notifiers: ['23'] as Set]]
    h.processLogEntry('r', [type: 'app', id: 233, name: 'Log Monitor', level: 'error', msg: 'a notification failed'])
    assert h.queued.isEmpty()
    h.processLogEntry('r', [type: 'app', id: 234, name: 'Other app', level: 'error', msg: 'x'])
    assert h.queued.size() == 1
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
