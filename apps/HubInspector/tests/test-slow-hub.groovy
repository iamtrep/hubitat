// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
// Extraction test: loads the cache helpers, fetchHubData(), fetchHubAlerts(), getHubInfo(),
// fetchHubMessages() and hubRequestInternal() from the shipped HubInspector.groovy and runs them
// against a stubbed httpGet and clock, on a hub that times out.
//  - one dashboard load's four hubData readers make one request when it times out
//  - a timed-out request is not retried; a refused connection is retried once
//  - the failure is forgotten after HUB_DATA_CACHE_TTL_MS, and a success is cached as before
//  - a timed-out /hub/messages is remembered for the same time
// Run: groovy apps/HubInspector/tests/test-slow-hub.groovy      (no hub)
// HI_SRC=<path> points it at another copy of the source.
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
File src = System.getenv('HI_SRC') ? new File(System.getenv('HI_SRC')) :
    new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '../HubInspector.groovy')
String text = src.text

// Brace-matched method body, skipping string literals and // comments.
String extract(String text, String sig) {
    int from = text.indexOf(sig)
    assert from > 0 : sig + ' not found'
    int i = text.indexOf('{', from), depth = 0
    while (i < text.length()) {
        char c = text.charAt(i)
        if (c == '/' && text.charAt(i + 1) == '/') { i = text.indexOf('\n', i); continue }
        if (c == '"' || c == "'") {
            char q = c; i++
            while (text.charAt(i) != q) { if (text.charAt(i) == '\\') i++; i++ }
        } else if (c == '{') depth++
        else if (c == '}') { depth--; if (depth == 0) return text.substring(from, i + 1) }
        i++
    }
    assert false : 'unbalanced ' + sig
}
StringBuilder body = new StringBuilder()
['private Object cachedFetch', 'private Object cachePeek', 'private void cachePut', 'Map fetchHubData()',
 'Map fetchHubAlerts(', 'Map getHubInfo(', 'List fetchHubMessages()', 'private Map hubMapRequest(',
 'private Object hubRequestInternal('].each { body.append(extract(text, it)).append('\n') }
def m = (text =~ /HUB_DATA_CACHE_TTL_MS\s*=\s*([0-9_]+)L/)
assert m.find()
String ttl = m.group(1)

String cls = """
import java.util.concurrent.ConcurrentHashMap
class Hub { String firmwareVersionString = '2.5.3.152'; String type = 'C-7'; String localIP = '10.0.0.2' }
class C {
    static final long HUB_DATA_CACHE_TTL_MS = ${ttl}L
    static final String HUB_DATA_PATH = '/hub2/hubData'
    static final String HUB_MESSAGES_PATH = '/hub/messages'
    static final String HUB_BASE = 'http://127.0.0.1:8080'
    final ConcurrentHashMap<String, Map> TTL_CACHE = new ConcurrentHashMap<>()
    Map location = [name: 'test', hubs: [new Hub()]]
    long clock = 1000L
    List calls = []          // paths requested
    Closure answer           // path -> data, or throws
    long now() { clock }
    void logNet(String s) {}
    void logError(String s) {}
    String getObjectClassName(Object o) { o.getClass().name }
    void httpGet(Map params, Closure cb) {
        calls << params.path
        Object data = answer(params.path)
        cb([success: true, data: data])
    }
${body}
}
return C
"""
def C = new GroovyShell().parse(cls).run()
long TTL = Long.parseLong(ttl.replace('_', ''))
Closure timesOut = { String p -> throw new java.net.SocketTimeoutException('Read timed out') }

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

t('a dashboard load on a timing-out hub requests hubData once') {
    def c = C.newInstance(); c.answer = timesOut
    // buildSharedCache, its fetchHubAlerts, getHubInfo(null), getAlertSignals' fetchHubAlerts
    Map hd = c.fetchHubData()
    c.fetchHubAlerts(hd); c.getHubInfo(hd); c.fetchHubAlerts(null)
    assert hd == null
    assert c.calls.count { it == '/hub2/hubData' } == 1 : "requests: ${c.calls}"
}
t('a timeout is not retried') {
    def c = C.newInstance(); c.answer = timesOut
    c.hubMapRequest('/x', 'x', 5)
    assert c.calls == ['/x'] : "requests: ${c.calls}"
}
t('a refused connection is retried once') {
    def c = C.newInstance(); c.answer = { String p -> throw new java.net.ConnectException('refused') }
    c.hubMapRequest('/x', 'x', 5)
    assert c.calls == ['/x', '/x'] : "requests: ${c.calls}"
}
t('the failure is forgotten after the TTL') {
    def c = C.newInstance(); c.answer = timesOut
    c.fetchHubData()
    c.clock += TTL + 1
    c.answer = { String p -> [model: 'C-7', alerts: [:]] }
    assert c.fetchHubData()?.model == 'C-7'
    assert c.calls.size() == 2
}
t('a success is cached for the TTL') {
    def c = C.newInstance(); c.answer = { String p -> [model: 'C-7', alerts: [:]] }
    c.fetchHubData(); c.clock += TTL - 1; c.fetchHubData()
    assert c.calls.size() == 1
}
t('a timed-out /hub/messages is remembered for the TTL') {
    def c = C.newInstance(); c.answer = timesOut
    assert c.fetchHubMessages() == []
    assert c.fetchHubMessages() == []
    assert c.calls == ['/hub/messages'] : "requests: ${c.calls}"
    c.clock += TTL + 1
    c.answer = { String p -> [messages: ['hello']] }
    assert c.fetchHubMessages() == [[text: 'hello']]
}

println "\n${pass} passed, ${fail} failed"
if (fail) System.exit(1)
