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
${['CODE_VERSION', 'VERSION_CHECKED', 'PATTERN_WARNED', 'PATTERN_WARN_INTERVAL_MS',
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
    Map counts = [:]
    void count(String n, long k = 1L) { counts[n] = ((counts[n] ?: 0L) as long) + k }
    long counted(String n) { (counts[n] ?: 0L) as long }
    boolean full = false       // the matched-line queue refuses
    boolean queueWork(Map item) { if (full) { count('e.workDropped'); return false }; queued << item; true }
    String maskSecrets(String s) { s }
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
${fn('private void matchFailed(')}
${fn('static boolean missingBridge(')}
${fn('static String notifyKey(')}
}
return H
"""
Class H = new GroovyShell().parse(host).run()
def newHost = { List<Map> filters ->
    [H.VERSION_CHECKED, H.PATTERN_WARNED, H.RECENT_EVENTS, H.EVENTS_THIS_MINUTE, H.SLOW_PATTERNS]*.clear()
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
    assert h.counts['f:1:taken'] == 1L && h.counts['f:1:limitedForIncident'] == 1L
}
t('without incidents (reminder 0) or without notification, a limited line is dropped and counted') {
    [filter(remindAfter: 0), filter(outputNotify: false)].each { Map f ->
        def h = newHost([f])
        5.times { h.clock += 6000; h.processLogEntry('b', line("storm ${it}")) }
        assert h.queued.size() == 3
        assert h.counts['f:1:limitedDropped'] == 2L && h.counts['f:1:taken'] == 3L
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
    assert h.queued.isEmpty()
    assert h.counts == ['e.admitted': 1L, 'f:1:seen': 1L, 'f:1:noMatch': 1L, 'e.unmatched': 1L]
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

// --- accounting: every admitted line ends in exactly one entry outcome, and every filter's view of it in one
Map balance(Map c, List<String> ids) {
    long admitted = (c['e.admitted'] ?: 0L) as long
    long ends = ['e.ownLine', 'e.noFilters', 'e.unmatched', 'e.matched', 'e.workDropped'].sum { (c[it] ?: 0L) as long } as long
    Map out = [entries: admitted - ends]
    ids.each { id ->
        long seen = (c["f:${id}:seen".toString()] ?: 0L) as long
        long parts = ['otherBridge', 'patternError', 'patternTimeout', 'failed', 'noMatch', 'taken', 'limitedForIncident', 'limitedDropped']
            .sum { (c["f:${id}:${it}".toString()] ?: 0L) as long } as long
        out[id] = seen - parts
    }
    return out
}
t('a mixed run balances: own lines, other bridges, bad and failing patterns, no match, limits, a full queue') {
    def h = newHost([filter(), filter(id: 2, label: 'other bridge', bridgeDni: 'x'), filter(id: 3, label: 'bad', includePattern: '(')])
    h.state.bridges = [[dni: 'b', hubAddress: '']]
    h.processLogEntry('b', [type: 'app', id: 7, name: 'Log Monitor', level: 'error', msg: 'own'])
    8.times { h.clock += 6000; h.processLogEntry('b', line("storm ${it}")) }
    h.processLogEntry('b', line('quiet') + [level: 'info'])
    h.full = true
    h.clock += 61000
    h.processLogEntry('b', line('refused'))
    h.state.filters = []
    h.processLogEntry('b', line('no filters'))
    Map c = h.counts
    assert balance(c, ['1', '2', '3']) == [entries: 0L, '1': 0L, '2': 0L, '3': 0L]
    assert c['e.admitted'] == 12L && c['e.ownLine'] == 1L && c['e.noFilters'] == 1L && c['e.workDropped'] == 1L
    assert c['f:2:otherBridge'] == 10L && c['f:3:patternError'] == 9L && c['f:3:noMatch'] == 1L   // the info line fails on level first
}
t('a filter whose check throws is skipped and counted; the other filters still get the line') {
    def h = newHost([filter(id: 1, includePattern: 'boom'), filter(id: 2, label: 'two')])
    int reads = 0
    Map bad = new HashMap(line('boom')) {   // the first read of the message throws: filter 1's pattern
        Object get(Object k) { if (k == 'msg' && reads++ == 0) throw new IllegalArgumentException('unreadable'); super.get(k) }
    }
    h.processLogEntry('b', bad)
    assert h.counts['f:1:failed'] == 1L && h.queued.size() == 1 && h.queued[0].filterIds == [2]
    assert balance(h.counts, ['1', '2']) == [entries: 0L, '1': 0L, '2': 0L]
    assert h.warns.any { it.contains('checking a line failed') }
}
t('a throw in dedupe is counted the same way') {
    def h = newHost([filter()])
    Map bad = new HashMap(line('boom')) {
        Object get(Object k) { if (k == 'name') throw new IllegalArgumentException('unreadable'); super.get(k) }
    }
    h.processLogEntry('b', bad)
    assert h.counts['f:1:failed'] == 1L && h.queued.isEmpty() && balance(h.counts, ['1']) == [entries: 0L, '1': 0L]
}

// --- bridges and notification settings
t('a filter on a deleted bridge is flagged; one on all bridges or a present one is not') {
    List<Map> bridges = [[dni: 'logmon-bridge-0'], [dni: 'logmon-bridge-2']]
    assert H.missingBridge(bridges, [bridgeDni: 'logmon-bridge-1'])
    assert !H.missingBridge(bridges, [bridgeDni: 'logmon-bridge-2'])
    assert !H.missingBridge(bridges, [bridgeDni: ''])
    assert !H.missingBridge(bridges, [:])
    assert H.missingBridge([], [bridgeDni: 'logmon-bridge-0'])
}
t('notification devices are kept under the filter id, which deleting another filter does not change') {
    assert H.notifyKey(3) == 'notifyDevices_f3'
    assert H.notifyKey('12') == 'notifyDevices_f12'
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
