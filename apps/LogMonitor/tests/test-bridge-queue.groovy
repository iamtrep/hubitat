// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for the pure helpers of LogMonitorBridge.groovy (pre-filter, capped queue,
// batch take, backlog timing, the own-hub address test, reading a remote hub's Log Monitor instances
// and their notification devices) and LogMonitor.groovy's wantedPairs() and isOwnHubAddress().
// Run: groovy apps/LogMonitor/tests/test-bridge-queue.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
File dir = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '..')
String bsrc = new File(dir, 'LogMonitorBridge.groovy').text
String psrc = new File(dir, 'LogMonitor.groovy').text

int from = bsrc.indexOf('// Pure helpers')
int to = bsrc.indexOf('// End of pure helpers')
assert from > 0 && to > from : 'pure helpers section not found'
def B = new GroovyShell().parse("import java.util.concurrent.ConcurrentLinkedQueue\nimport java.util.concurrent.atomic.AtomicInteger\nclass B {\n${bsrc.substring(from, to)}\n}\nreturn B").run()

int pf = psrc.indexOf('static List<String> wantedPairs')
int pt = psrc.indexOf('// Tells each bridge its wanted set')
assert pf > 0 && pt > pf : 'wantedPairs not found'
def P = new GroovyShell().parse("class P {\n${psrc.substring(pf, pt)}\n}\nreturn P").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

String frame(String type, String level, String msg = 'hello') {
    '{"name":"Dev","msg":"' + msg + '","id":12,"time":"2026-11-09 10:00:00.000","type":"' + type + '","level":"' + level + '"}'
}

// --- frameField / wantedFrame
t('frameField reads type and level') {
    assert B.frameField(frame('dev', 'warn'), 'type') == 'dev'
    assert B.frameField(frame('dev', 'warn'), 'level') == 'warn'
    assert B.frameField('{"x":1}', 'level') == null
}
t('a quoted "level":"error" inside msg does not fool the field read') {
    String f = frame('app', 'info', 'said \\"level\\":\\"error\\" &quot;level&quot;:&quot;error&quot;')
    assert B.frameField(f, 'level') == 'info'
}
t('wanted set keeps wanted pairs, drops the rest') {
    Set w = ['dev/error', 'app/warn'] as Set
    assert B.wantedFrame(frame('dev', 'error'), w)
    assert B.wantedFrame(frame('app', 'warn'), w)
    assert !B.wantedFrame(frame('dev', 'warn'), w)
    assert !B.wantedFrame(frame('app', 'error'), w)
    assert !B.wantedFrame(frame('sys', 'error'), w)
}
t('empty wanted set drops every known type') { assert !B.wantedFrame(frame('dev', 'error'), [] as Set) }
t('no wanted set (not fetched yet) keeps everything') { assert B.wantedFrame(frame('dev', 'trace'), null) }
t('frame without type or level, or of another type, is kept for drain()') {
    Set w = ['dev/error'] as Set
    assert B.wantedFrame('{"msg":"x"}', w)
    assert B.wantedFrame('not json', w)
    assert B.wantedFrame(frame('hub', 'info'), w)
}

// --- capped queue
t('offerCapped accepts up to the cap, then refuses and leaves the queue alone') {
    def q = new java.util.concurrent.ConcurrentLinkedQueue<String>()
    def d = new java.util.concurrent.atomic.AtomicInteger()
    int dropped = 0
    (1..2500).each { if (!B.offerCapped(q, d, 2000, "f${it}")) dropped++ }
    assert d.get() == 2000 && q.size() == 2000 && dropped == 500
    assert q.peek() == 'f1'          // the newest are dropped, the oldest kept
}
t('takeBatch takes up to n oldest first and keeps the depth counter right') {
    def q = new java.util.concurrent.ConcurrentLinkedQueue<String>()
    def d = new java.util.concurrent.atomic.AtomicInteger()
    (1..450).each { B.offerCapped(q, d, 2000, "f${it}") }
    List b = B.takeBatch(q, d, 200)
    assert b.size() == 200 && b[0] == 'f1' && b[199] == 'f200' && d.get() == 250
    assert B.takeBatch(q, d, 200).size() == 200
    List last = B.takeBatch(q, d, 200)
    assert last.size() == 50 && d.get() == 0 && q.isEmpty()
    assert B.takeBatch(q, d, 200).isEmpty()
}
t('a full queue accepts again after a drain') {
    def q = new java.util.concurrent.ConcurrentLinkedQueue<String>()
    def d = new java.util.concurrent.atomic.AtomicInteger()
    (1..2000).each { B.offerCapped(q, d, 2000, "f${it}") }
    assert !B.offerCapped(q, d, 2000, 'x')
    B.takeBatch(q, d, 200)
    assert B.offerCapped(q, d, 2000, 'x') && d.get() == 1801
}
t('sustained 500/s in, 200/s out: depth stops at the cap and drops are counted') {
    def q = new java.util.concurrent.ConcurrentLinkedQueue<String>()
    def d = new java.util.concurrent.atomic.AtomicInteger()
    int dropped = 0, taken = 0
    (1..10).each { sec ->
        (1..500).each { if (!B.offerCapped(q, d, 2000, 'f')) dropped++ }
        taken += B.takeBatch(q, d, 200).size()
    }
    assert taken == 2000 && d.get() <= 2000 && (5000 - dropped) == taken + d.get() && dropped > 0
}

// --- backlog timer
t('backlogExceeded') {
    assert !B.backlogExceeded(null, 100000L, 30000L)
    assert !B.backlogExceeded(70000L, 100000L, 30000L)   // exactly 30 s is not over
    assert B.backlogExceeded(69999L, 100000L, 30000L)
}

// --- parent wanted set
t('a gap opens on the first close and ends when the socket opens') {
    Map g = new java.util.concurrent.ConcurrentHashMap()
    B.gapDown(g, 1000L)
    B.gapDown(g, 5000L)            // a second close inside the same gap moves nothing
    assert g.downSince == 1000L && !g.gaps
    B.gapUp(g, 61000L)
    assert g.gaps == 1 && g.downMs == 60000L && !g.containsKey('downSince')
    B.gapUp(g, 70000L)             // an open with no gap counts nothing
    assert g.gaps == 1
    B.gapDown(g, 100000L); B.gapUp(g, 130000L)
    assert g.gaps == 2 && g.downMs == 90000L
}
t('wantedPairs: union over filters for this bridge or all bridges') {
    List fs = [
        [bridgeDni: '', monitorDev: true, monitorApp: false, monitorSys: false, levels: ['error']],
        [bridgeDni: 'b1', monitorDev: false, monitorApp: true, monitorSys: true, levels: ['warn', 'error']],
        [bridgeDni: 'b2', monitorDev: true, monitorApp: true, monitorSys: true, levels: ['info']],
    ]
    assert P.wantedPairs(fs, 'b1') as Set == ['dev/error', 'app/warn', 'app/error', 'sys/warn', 'sys/error'] as Set
    assert P.wantedPairs(fs, 'b3') as Set == ['dev/error'] as Set
    assert P.wantedPairs([], 'b1') == []
}

// --- own hub, and the remote hub's Log Monitor instances (finding 5)
t('the bridge and the app agree on which addresses name this hub') {
    String af = psrc.substring(psrc.indexOf('static boolean isOwnHubAddress'))
    def A = new GroovyShell().parse("class A {\n${af.substring(0, af.indexOf('\n}\n') + 3)}\n}\nreturn A").run()
    ['', null, '127.0.0.1:8080', 'localhost', '192.0.2.5', '192.0.2.5:80', 'http://192.0.2.5/', '192.0.2.50', '10.0.0.5'].each {
        assert B.isOwnHubAddress(it, '192.0.2.5') == A.isOwnHubAddress(it, '192.0.2.5') : it
    }
    assert B.isOwnHubAddress('192.0.2.5:8080', '192.0.2.5') && !B.isOwnHubAddress('192.0.2.50', '192.0.2.5')
}
// Shapes as read from a C-8 Pro on 2.5.3.147: appsList data.type is the app type name, statusJson
// device inputs carry their ids in deviceIdsForDeviceList.
Map appsList = [apps: [
    [data: [id: 233, appTypeId: 547, name: 'My log watcher', type: 'Log Monitor'], children: []],
    [data: [id: 15, name: 'Test Value', type: 'Rule-5.1'], children: [[data: [id: 16, type: 'Log Monitor'], children: []]]],
    [data: [id: 40, name: 'Log Monitor', type: 'Simple Automation Rules']]]]
t('Log Monitor instances are found by app type, children included, not by label') {
    assert B.peerAppIds(appsList) == ['233', '16']
    assert B.peerAppIds([apps: []]) == [] && B.peerAppIds('<html>login</html>') == [] && B.peerAppIds(null) == []
}
t('notification device ids come from the capability.notification inputs only') {
    Map status = [appSettings: [
        [name: 'notifyDevices_0', type: 'capability.notification', multiple: true, value: null, deviceIdsForDeviceList: [23]],
        [name: 'notifyDevices_1', type: 'capability.notification', deviceIdsForDeviceList: [23, 31]],
        [name: 'notifyDevices_2', type: 'capability.notification', deviceIdsForDeviceList: []],
        [name: 'switches', type: 'capability.switch', deviceIdsForDeviceList: [5]]]]
    assert B.notifierIds(status) == ['23', '31']
    assert B.notifierIds([:]) == [] && B.notifierIds('<html/>') == []
}

// --- log text: the exact inverse of the socket's escaping (& < > " ' only, one pass)

t('cutLine: a line that fits comes back as it is (the same object)') {
    String s = 'x' * 4096
    assert B.cutLine(s, 4096).is(s) && B.cutLine(null, 10) == null
}
t('cutLine: a longer line is cut to the limit and says how many characters went') {
    [4097, 5000, 65536, 1048576].each { int len ->
        String s = 'a' * len
        String c = B.cutLine(s, 4096)
        def m = c =~ / \[cut: (\d+) characters\]$/
        assert m.find() : c[-40..-1]
        int kept = c.length() - m.group(0).length()
        assert c.length() <= 4096 && kept + (m.group(1) as int) == len
    }
}
t('cutLine: never splits a surrogate pair') {
    String s = 'a' * 4060 + ('\uD83D\uDE00' * 100)
    String c = B.cutLine(s, 4096)
    String body = c.substring(0, c.indexOf(' [cut: '))
    assert !Character.isHighSurrogate(body.charAt(body.length() - 1))
}
t('unescapeLogText: the five characters the socket escapes come back, apostrophe included') {
    assert B.unescapeLogText('amp&amp; lt&lt; gt&gt; quot&quot; apos&apos; end') == 'amp& lt< gt> quot" apos\' end'
}
t('unescapeLogText: one pass, so text that held an entity arrives as written') {
    assert B.unescapeLogText('literal &amp;amp; &amp;lt; &amp;apos; &amp;nbsp;') == 'literal &amp; &lt; &apos; &nbsp;'
}
t('unescapeLogText: other entities and bare ampersands are left as they are') {
    assert B.unescapeLogText('&eacute; &nbsp; &#39; &bogus; a & b') == '&eacute; &nbsp; &#39; &bogus; a & b'
}
t('unescapeLogText: non-ASCII, tab, newline and null pass through') {
    assert B.unescapeLogText('é €  \tx\ny') == 'é €  \tx\ny'
    assert B.unescapeLogText(null) == null
    assert B.unescapeLogText('') == ''
}

// --- async login
t('headerValues: every header of a name, in any case, as 2.5.3 iterates them (entries with name and value)') {
    List h = [[name: 'Set-Cookie', value: 'a=1; Path=/'], [name: 'set-cookie', value: 'HUBSESSION=xyz; Path=/'],
              [name: 'Location', value: 'http://10.0.0.2/']]
    assert B.headerValues(h, 'Set-Cookie') == ['a=1; Path=/', 'HUBSESSION=xyz; Path=/']
    assert B.headerValues(h, 'LOCATION') == ['http://10.0.0.2/']
    assert B.headerValues(h, 'Retry-After') == []
    assert B.headerValues(null, 'Location') == []
}
t('headerValues: a 2.5.0 Map of String values, and a value that is itself an entry') {
    assert B.headerValues([Location: 'http://10.0.0.2/', 'Set-Cookie': 'HUBSESSION=q'], 'location') == ['http://10.0.0.2/']
    assert B.headerValues([[name: 'Location', value: [value: 'http://x/']]], 'Location') == ['http://x/']
}
t('loginCookie: a 302 away from /login is success, with its session cookie or none') {
    assert B.loginCookie(302, 'http://10.0.0.2/', ['a=1', 'HUBSESSION=xyz; Path=/; HttpOnly']) == 'HUBSESSION=xyz'
    assert B.loginCookie(302, 'http://10.0.0.2/', []) == ''
    assert B.loginCookie(302, null, ['HUBSESSION=xyz']) == 'HUBSESSION=xyz'
}
t('loginCookie: the login page again, a redirect to /login, or a failed call is a failed login') {
    assert B.loginCookie(200, null, ['HUBSESSION=unauth']) == null
    assert B.loginCookie(302, 'http://10.0.0.2/login?loginRedirect=%2F', ['HUBSESSION=unauth']) == null
    assert B.loginCookie(408, null, []) == null
    assert B.loginCookie(500, null, []) == null
}
t('loginCookie: a wrong password on a secured hub answers 200 with no cookie (2.5.3.149, C-7): a failed login') {
    assert B.loginCookie(200, null, []) == null
}
t('hubSecurity: GET /logout with no session redirects to /login on a secured hub, to / on one without') {
    assert B.hubSecurity(302, 'http://10.0.0.2/login') == 'on'
    assert B.hubSecurity(302, 'http://10.0.0.2/login?loginRedirect=%2F') == 'on'
    assert B.hubSecurity(302, 'http://10.0.0.2/') == 'off'
    assert B.hubSecurity(301, '/') == 'off'
}
t('hubSecurity: an error, a timeout or an answer with no redirect is unknown, and the bridge logs in as before') {
    assert B.hubSecurity(408, null) == 'unknown'
    assert B.hubSecurity(500, null) == 'unknown'
    assert B.hubSecurity(0, null) == 'unknown'
    assert B.hubSecurity(200, null) == 'unknown'
    assert B.hubSecurity(302, null) == 'unknown'
    assert B.hubSecurity(302, '') == 'unknown'
}
t('loginRejected: an answered login with no session is rejected; a timeout or a failed call is not') {
    assert B.loginRejected(200, false, null)
    assert B.loginRejected(302, true, null)          // a redirect back to /login
    assert !B.loginRejected(302, true, 'HUBSESSION=x')
    assert !B.loginRejected(302, true, '')            // success with no cookie set
    assert !B.loginRejected(408, true, null)
    assert !B.loginRejected(500, true, null)
    assert !B.loginRejected(0, true, null)
}
t('rejectReport: reported when it starts, then once a day, quiet between') {
    long day = 86400000L
    assert B.rejectReport(null, null, 0L, day) == 'first'
    assert B.rejectReport(1000L, 1000L, 1000L + 3600000L, day) == 'quiet'
    assert B.rejectReport(1000L, 1000L, 1000L + day - 1, day) == 'quiet'
    assert B.rejectReport(1000L, 1000L, 1000L + day, day) == 'remind'
    assert B.rejectReport(1000L, null, 5000L, day) == 'remind'
}
t('formBody: fields URL-encoded, so a password with & = + and spaces arrives whole') {
    assert B.formBody([username: 'me', password: 'a&b=c+d e']) == 'username=me&password=a%26b%3Dc%2Bd+e'
    assert B.formBody([username: 'me', password: null]) == 'username=me&password='
}

// --- connection flag and stuck connects
t('the connection flag is not kept in driver state, which any method writes back whole when it ends') {
    assert !(bsrc =~ /state\.wsConnected|state\.lastConnectionTime/)
}
t('a bridge left down is reconnected only once no connect has started for the whole limit') {
    assert !B.connectOverdue(null, 1000000L, 600000L)
    assert !B.connectOverdue(500000L, 1000000L, 600000L)
    assert B.connectOverdue(400000L, 1000000L, 600000L)
}

// --- checkSilence() while not connected, run against stubs
String extractMethod(String text, String signature) {
    int start = text.indexOf(signature)
    assert start >= 0 : "signature not found: ${signature}"
    int depth = 0
    for (int i = text.indexOf('{', start); i < text.length(); i++) {
        if (text[i] == '{') depth++
        else if (text[i] == '}') { depth--; if (depth == 0) return text.substring(start, i + 1) }
    }
    throw new IllegalStateException("unbalanced braces for: ${signature}")
}
// Returns how many times reconnect() ran after one checkSilence() with a connect started 11 min ago.
int silenceReconnects(String src, String status, Map st) {
    long t0 = 10000000L
    int calls = 0
    def bind = new Binding(
        silenceTimeout: 15, DEFAULT_SILENCE_MINS: 15, autoReconnect: true, state: st,
        device: [id: 7, currentValue: { String n -> status }],
        INTENTIONAL_DISCONNECT: [:], CONNECT_STARTED: ['7': t0 - 660000L], CONNECT_STUCK_MS: 600000L,
        now: { -> t0 }, wsConnected: { -> false }, reconnect: { -> calls++ }, logInfo: { String m -> },
        connectOverdue: { Long s, long n, long lim -> s != null && n - s >= lim })
    new GroovyShell(bind).parse(extractMethod(src, 'void checkSilence() {') + "\ncheckSilence()\n").run()
    return calls
}
t('a bridge disconnected by hand stays down after a reboot or code save') {
    assert silenceReconnects(bsrc, 'disconnected', [:]) == 0
}
t('a bridge whose connect was lost is reconnected after the limit') {
    assert silenceReconnects(bsrc, 'connecting', [:]) == 1
}
t('a rejected login waits for its own retry') {
    assert silenceReconnects(bsrc, 'login failed', [loginRejectedSince: 1L]) == 0
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
