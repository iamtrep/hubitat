// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
// Offline extraction test for BlinkManager: homescreen 401 limit, minimum poll gap, clip cursor.
// Loads the shipped functions by name from BlinkManager.groovy and runs them on a stub.
// Run: groovy integrations/Blink/tests/test-poll-guards.groovy      (no hub)
// SRC overrides the source file (used to run the test against an older copy).
class ChildDeviceWrapper {
    String deviceNetworkId; String blink; List updates = []; String lastClip = null
    String getDataValue(String k) { blink }
    Object currentValue(String a) { a == 'lastClipTime' ? lastClip : null }
    void handleCameraUpdate(Map u) { updates << u }
}
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field String srcPath = System.getenv('SRC') ?: new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '../BlinkManager.groovy').path
@Field String src = new File(srcPath).text

String extract(String name) {
    java.util.regex.Matcher m = src =~ /(?m)^(?:private\s+)?(?:static\s+)?(?:void|boolean|long|String|List<Map>|Set<String>)\s+${name}\(/
    assert m.find() : "function not found: ${name}"
    int start = m.start(); int open = src.indexOf('{', start); int depth = 0; int i = open
    for (; i < src.length(); i++) { char c = src.charAt(i); if (c == '{') depth++; else if (c == '}') { depth--; if (depth == 0) { i++; break } } }
    return src.substring(start, i)
}
String constant(String name) {
    java.util.regex.Matcher m = src =~ /(?m)^@Field (static final [^\n]*\b${name}\b[^\n]*)$/
    return m.find() ? m.group(1) : ''   // a missing constant (older source) is left out
}
List<String> consts = ['HOMESCREEN_MIN_GAP_MS', 'HOMESCREEN_401_REFRESH_LIMIT', 'CLIP_INITIAL_WINDOW_SEC', 'CLIP_OVERLAP_SEC', 'DNI_PREFIX_CAMERA', 'HTTP_TIMEOUT'].collect { constant(it) }
List<String> funcs = ['pollHomescreen', 'handleHomescreenResponse', 'recentClipsResponse', 'isTransientStatus', 'fetchRecentClips', 'clipBefore', 'clipPath', 'liveViewClip'].collect { extract(it) }
// An older source has no pollHomescreenNow: its pollHomescreen is the immediate poll.
funcs << (src.contains('void pollHomescreenNow(') ? extract('pollHomescreenNow') : 'void pollHomescreenNow() { pollHomescreen() }')
if (src =~ /(?m)^(?:private\s+)?static\s+long\s+nextClipCursor\(/) funcs << extract('nextClipCursor')
if (src.contains('filterToNetworks(')) funcs << extract('filterToNetworks')
if (src.contains('parseNetworkSelection(')) funcs << extract('parseNetworkSelection')

String harness = """
class H {
    ${consts.join('\n    ')}
    Map state = [:]; Map atomicState = [:]; long clock = 1_000_000_000L
    boolean authed = true; boolean refreshOk = true
    List calls = []; List<ChildDeviceWrapper> kids = []
    long now() { clock }
    void checkVersion() {}
    void logSched(String m) {}; void logNet(String m) {}; void logTrace(String m) {}; void logWarn(String m) { calls << 'warn' }
    void logError(String m) { calls << 'error' }; void logInfo(String m) {}; void logDebug(String m) {}
    boolean isAuthenticated() { authed }
    void fetchTierInfo(boolean a) {}
    void ensureValidToken() {}
    Map bearerHeaders() { [:] }
    void asynchttpGet(String cb, Map p, Map d = null) { calls << "get:" + cb }
    void asynchttpPost(String cb, Map p, Map d = null) { calls << "post:" + cb; sent = p }
    Map sent
    void runIn(int s, String m) { calls << "runIn:" + m }
    void runInMillis(long ms, String m, Map o = null) { calls << "runInMillis:" + m }
    boolean refreshAccessToken() { calls << 'refresh'; refreshOk }
    void clearTokensOnly() { calls << 'clearTokens' }
    void markChildrenOffline(String r) { calls << 'offline' }
    void noteRetryAfter(Object r) {}
    void noteCloudFailure(String m) { calls << 'cloudFailure' }
    String clearCloudFailures() { null }
    void processHomescreen(Map j, String r = null) { calls << 'process' }
    String describeHttpBody(Object r) { '' }
    List getChildDevices() { kids }
    boolean networkManaged(String id) { true }
    String restBase(String t) { 'https://rest-' + t + '.example' }
${funcs.join('\n')}
}
return H
"""
Class Hc = new GroovyShell(getClass().classLoader).parse(harness).run()

class Resp {
    int status; boolean error = false; String msg = ''; Object json = null
    int getStatus() { status }
    boolean hasError() { error || status >= 300 || status == 0 }
    String getErrorMessage() { msg }
    Object getJson() { json }
}

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

// N-2: homescreen 401
t('first 401 spends one refresh and retries in 3 s', {
    def h = Hc.newInstance()
    h.handleHomescreenResponse(new Resp(status: 401), [:])
    assert h.calls.count('refresh') == 1
    assert h.calls.contains('runIn:pollHomescreenNow')
})
t('repeated 401s stop spending refreshes and sign out', {
    def h = Hc.newInstance()
    // The session is signed out once tokens are cleared, so no further polls arrive after that.
    int n = 0
    while (n < 10 && !h.calls.contains('clearTokens')) { h.handleHomescreenResponse(new Resp(status: 401), [:]); n++ }
    assert h.calls.contains('clearTokens') : "still refreshing after ${n} 401s"
    assert h.calls.count('refresh') == 1 : "refreshes: ${h.calls.count('refresh')}"
})
t('a failed refresh does not schedule the 3 s retry', {
    def h = Hc.newInstance(); h.refreshOk = false
    h.handleHomescreenResponse(new Resp(status: 401), [:])
    assert !h.calls.any { it.toString().startsWith('runIn') }
})
t('a successful homescreen resets the 401 budget', {
    def h = Hc.newInstance()
    h.handleHomescreenResponse(new Resp(status: 401), [:])
    h.handleHomescreenResponse(new Resp(status: 200, json: [networks: [[id: 1]]]), [:])
    h.calls.clear()
    h.handleHomescreenResponse(new Resp(status: 401), [:])
    assert h.calls.count('refresh') == 1 && !h.calls.contains('clearTokens')
})

// N-5: minimum gap
t('refresh calls inside the gap send nothing and share one deferred run', {
    def h = Hc.newInstance(); h.state.accountId = 'a'; h.state.tier = 'prod'
    h.pollHomescreen()
    5.times { h.clock += 2000L; h.pollHomescreen() }
    assert h.calls.count('get:handleHomescreenResponse') == 1 : "sent: ${h.calls.count('get:handleHomescreenResponse')}"
    assert h.calls.contains('runInMillis:pollHomescreen')
})
t('a call after the gap sends', {
    def h = Hc.newInstance(); h.state.accountId = 'a'; h.state.tier = 'prod'
    h.pollHomescreen(); h.clock += 31_000L; h.pollHomescreen()
    assert h.calls.count('get:handleHomescreenResponse') == 2
})
t('a scheduled tick 60 s apart, a little early, is not deferred', {
    def h = Hc.newInstance(); h.state.accountId = 'a'; h.state.tier = 'prod'
    h.pollHomescreen(); h.clock += 59_900L; h.pollHomescreen()
    assert h.calls.count('get:handleHomescreenResponse') == 2
})

// N-3: clips
Closure camera = { String name -> def c = new ChildDeviceWrapper(deviceNetworkId: 'blink-camera-1', blink: name); c }
t('a timeout keeps the cursor and sends no motion state', {
    def h = Hc.newInstance(); h.state.tier = 'prod'; h.kids = [camera('Porch')]
    h.atomicState.lastClipFetchTime = 1_000_000L
    h.recentClipsResponse(new Resp(status: 408, error: true, msg: 'timeout'), [sentAt: 1_000_030L])
    assert h.atomicState.lastClipFetchTime == 1_000_000L : "cursor ${h.atomicState.lastClipFetchTime}"
    assert h.kids[0].updates.isEmpty() : "dispatched ${h.kids[0].updates}"
})
t('a 5xx keeps the cursor', {
    def h = Hc.newInstance(); h.state.tier = 'prod'; h.kids = [camera('Porch')]
    h.atomicState.lastClipFetchTime = 1_000_000L
    h.recentClipsResponse(new Resp(status: 503), [sentAt: 1_000_030L])
    assert h.atomicState.lastClipFetchTime == 1_000_000L
})
t('a long outage bounds the lookback', {
    def h = Hc.newInstance(); h.state.tier = 'prod'
    h.atomicState.lastClipFetchTime = 1_000_000L
    h.recentClipsResponse(new Resp(status: 503), [sentAt: 1_100_000L])
    assert h.atomicState.lastClipFetchTime == 1_100_000L - 3600L
})
t('a 4xx moves the cursor on', {
    def h = Hc.newInstance(); h.state.tier = 'prod'
    h.atomicState.lastClipFetchTime = 1_000_000L
    h.recentClipsResponse(new Resp(status: 400), [sentAt: 1_000_030L])
    assert h.atomicState.lastClipFetchTime == 1_000_030L
})
t('success moves the cursor to the send time, not the callback time', {
    def h = Hc.newInstance(); h.state.tier = 'prod'; h.kids = [camera('Porch')]
    h.clock = 1_000_040_000L
    h.atomicState.lastClipFetchTime = 1_000_000L
    h.recentClipsResponse(new Resp(status: 200, json: [media: []]), [sentAt: 1_000_030L])
    assert h.atomicState.lastClipFetchTime == 1_000_030L : "cursor ${h.atomicState.lastClipFetchTime}"
    assert h.kids[0].updates == [[motion: 'inactive']]
})

// Clip window overlap
t('the window starts CLIP_OVERLAP_SEC before the cursor', {
    def h = Hc.newInstance(); h.state.accountId = 'a'; h.state.tier = 'prod'
    h.atomicState.lastClipFetchTime = 1_000_000L
    h.fetchRecentClips()
    String sent = h.sent.query.start_time
    String want = new Date((1_000_000L - h.CLIP_OVERLAP_SEC) * 1000L).format("yyyy-MM-dd'T'HH:mm:ssZ", TimeZone.getTimeZone("UTC"))
    assert sent == want : "since ${sent}, want ${want}"
})
t('a clip already reported in the overlap is not motion again', {
    def h = Hc.newInstance(); h.state.tier = 'prod'
    def c = camera('Porch'); c.lastClip = '2026-11-21T23:22:42+00:00'; h.kids = [c]
    h.recentClipsResponse(new Resp(status: 200, json: [media: [[device_name: 'Porch', media: '/c.mp4', created_at: '2026-11-21T23:22:42+00:00']]]), [sentAt: 1_000_030L])
    assert c.updates == [[motion: 'inactive']] : "dispatched ${c.updates}"
})
t('a newer clip in the overlap is motion', {
    def h = Hc.newInstance(); h.state.tier = 'prod'
    def c = camera('Porch'); c.lastClip = '2026-11-21T23:22:42+00:00'; h.kids = [c]
    h.recentClipsResponse(new Resp(status: 200, json: [media: [[device_name: 'Porch', media: '/d.mp4', created_at: '2026-11-21T23:24:10+00:00']]]), [sentAt: 1_000_030L])
    assert c.updates[0].motion == 'active' && c.updates[0].lastClipTime == '2026-11-21T23:24:10+00:00'
})

t('the window never starts more than the initial lookback before now', {
    def h = Hc.newInstance(); h.state.accountId = 'a'; h.state.tier = 'prod'
    h.atomicState.lastClipFetchTime = 1_000L
    h.fetchRecentClips()
    String want = new Date((1_000_000L - 3600L - h.CLIP_OVERLAP_SEC) * 1000L).format("yyyy-MM-dd'T'HH:mm:ssZ", TimeZone.getTimeZone("UTC"))
    assert h.sent.query.start_time == want : "${h.sent.query.start_time}, want ${want}"
})
t('a clip from before the window is not motion on a camera that never had one', {
    def h = Hc.newInstance(); h.state.tier = 'prod'; h.kids = [camera('Porch')]
    List m = [[device_name: 'Porch', media: '/c.mp4', created_at: '2026-11-21T23:22:42+00:00']]
    h.recentClipsResponse(new Resp(status: 200, json: [media: m]), [sentAt: 1_000_030L, since: '2026-11-21T23:22:43+0000'])
    assert h.kids[0].updates == [[motion: 'inactive']] : "dispatched ${h.kids[0].updates}"
    h.recentClipsResponse(new Resp(status: 200, json: [media: m]), [sentAt: 1_000_030L, since: '2026-11-21T23:22:42+0000'])
    assert h.kids[0].updates[1].motion == 'active'
})
t('a full clip URL moves to the region host, and names are trimmed', {
    def h = Hc.newInstance(); h.state.tier = 'u1'; h.kids = [camera('Porch ')]
    h.recentClipsResponse(new Resp(status: 200, json: [media: [[device_name: 'Porch', media: 'https://other.example/api/v4/x/contents?a=1', created_at: '2026-11-21T23:22:42+00:00']]]), [sentAt: 1_000_030L])
    assert h.kids[0].updates[0].lastClipUrl == 'https://rest-u1.example/api/v4/x/contents?a=1' : "${h.kids[0].updates}"
})
Closure clip = { String at, String kind -> [device_name: 'Porch', media: "/${at}.mp4".toString(), created_at: "2026-11-21T23:${at}:00+00:00".toString(), source: kind, event_type: kind] }
Closure run = { String last, List media ->
    def h = Hc.newInstance(); h.state.tier = 'prod'; def c = camera('Porch'); c.lastClip = last; h.kids = [c]
    h.recentClipsResponse(new Resp(status: 200, json: [media: media]), [sentAt: 1_000_030L])
    c.updates[0]
}
t('a live view clip updates the clip but is not motion', {
    Map u = run(null, [clip('10', 'liveview')])
    assert u.motion == 'inactive' && u.lastClipTime == '2026-11-21T23:10:00+00:00' && u.lastClipUrl : "${u}"
})
t('a motion clip older than a live view in the same answer is motion', {
    Map u = run('2026-11-21T23:01:00+00:00', [clip('10', 'liveview'), clip('05', 'pir')])
    assert u.motion == 'active' && u.lastClipTime == '2026-11-21T23:10:00+00:00' : "${u}"
})
t('a live view after a motion clip already reported is not motion', {
    assert run('2026-11-21T23:05:00+00:00', [clip('10', 'liveview'), clip('05', 'pir')]).motion == 'inactive'
})
t('a clip with an unknown source is motion', {
    assert run(null, [clip('10', 'button')]).motion == 'active'
})
t('an entry without a video is not motion', {
    def h = Hc.newInstance(); h.state.tier = 'prod'; h.kids = [camera('Porch')]
    h.recentClipsResponse(new Resp(status: 200, json: [media: [[device_name: 'Porch', media: null, created_at: '2026-11-21T23:22:42+00:00']]]), [sentAt: 1_000_030L])
    assert h.kids[0].updates == [[motion: 'inactive']]
})
t('a 200 without a media list is an error: cursor kept, no motion state', {
    def h = Hc.newInstance(); h.state.tier = 'prod'; h.kids = [camera('Porch')]
    h.atomicState.lastClipFetchTime = 1_000_000L
    h.recentClipsResponse(new Resp(status: 200, json: [message: 'x']), [sentAt: 1_000_030L])
    assert h.atomicState.lastClipFetchTime == 1_000_000L && h.kids[0].updates.isEmpty() && h.calls.contains('warn')
})

// Managed networks
t('no selection keeps every network, camera and sync module', {
    def h = Hc.newInstance()
    List items = [[id: 1, network_id: 10], [id: 2, network_id: 20]]
    assert h.filterToNetworks(items, [] as Set, false).size() == 2
    assert h.filterToNetworks(items, null, false).size() == 2
})
t('a selection keeps only its networks and their cameras', {
    def h = Hc.newInstance()
    assert h.filterToNetworks([[id: 10], [id: 20]], ['10'] as Set, true)*.id == [10]
    assert h.filterToNetworks([[id: 1, network_id: 10], [id: 2, network_id: 20], [id: 3]], ['20'] as Set, false)*.id == [2]
})

t('the selection reads a list, a comma string or a JSON string alike', {
    def h = Hc.newInstance()
    assert h.parseNetworkSelection(['102426', '189911']) == ['102426', '189911'] as Set
    assert h.parseNetworkSelection('102426,189911') == ['102426', '189911'] as Set
    assert h.parseNetworkSelection('["60748"]') == ['60748'] as Set
    assert h.parseNetworkSelection(null).isEmpty() && h.parseNetworkSelection('').isEmpty()
})

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
