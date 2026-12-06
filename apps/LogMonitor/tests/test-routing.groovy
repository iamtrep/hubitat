// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for LogMonitor.groovy's processLogEntry: which filters a line goes to, and
// what happens to a line held back by dedupe or the per-minute limit. The shipped processLogEntry,
// matchesFilter, isDuplicate, isRateLimited and limitedLineCounts run in a small host class; the
// work queue is a stub, so the test checks what is queued, not the outputs.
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
class H {
${['CODE_VERSION', 'VERSION_CHECKED', 'PATTERN_WARNED', 'PATTERN_WARN_INTERVAL_MS', 'LIMITED',
   'RECENT_EVENTS', 'EVENTS_THIS_MINUTE', 'MAX_DEDUPE_HISTORY', 'ID_SETS', 'MAX_ID_SETS'].collect { fieldLine(it) }.join('\n')}
    Map app = [id: 7]
    Map state = [:]
    long clock = 1000000L
    List<Map> queued = []
    long now() { clock }
    void logWarn(String m) {}
    void logDebug(String m) {}
    void migrateFilters() {}
    void checkVersion() {}
    void queueWork(Map item) { queued << item }
    void drain() {}
${fn('private String filterKey(')}
${fn('static boolean isLocalBridge(')}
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
    [H.VERSION_CHECKED, H.PATTERN_WARNED, H.LIMITED, H.RECENT_EVENTS, H.EVENTS_THIS_MINUTE]*.clear()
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

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
