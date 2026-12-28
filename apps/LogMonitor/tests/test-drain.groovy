// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for LogMonitor.groovy's single-drainer pattern (drain), dedupe
// (isDuplicate) and per-minute rate limit (isRateLimited, perMinuteLimit). The shipped functions and the static
// maps they use are cut out of the source and run in a small host class; drainPass, now() and the
// logger are stubs, so the test checks the guard and the re-check, not the outputs. Also the queues:
// queueWork's cap on matched lines and its merging of control work (mergePostResult).
// Run: groovy apps/LogMonitor/tests/test-drain.groovy      (no hub; ~3 s)
import groovy.transform.Field
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
@Field int pass = 0
@Field int fail = 0
@Field File dir = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '..')
@Field String src = new File(dir, 'LogMonitor.groovy').text

String fn(String startMarker, String endMarker) {
    int a = src.indexOf(startMarker)
    assert a >= 0 : "${startMarker} not found"
    int b = src.indexOf(endMarker, a)
    assert b > a : "end of ${startMarker} not found"
    return src.substring(a, b)
}
// Static maps and constants, exactly as shipped (minus the @Field annotation)
String fields = src.readLines().findAll { it =~ /^@Field static final .* (MAX_DEDUPE_HISTORY|RECENT_EVENTS|EVENTS_THIS_MINUTE|WORK|DRAINING|MAX_MATCH_ITEMS|WORK_SIZE|CONTROL|COUNTS|COUNTS_SINCE|NAMES_WORK|MAX_NAMES_WORK|HTTP_STOP_STATUSES|DRAIN_BUDGET_MS|DRAIN_HANDOFF_MS)\b/ }
    .collect { it.replace('@Field ', '') }.join('\n')
assert fields.readLines().size() == 15 : 'expected fifteen shipped @Field lines'
String drainSrc = fn('private void drain()', '\n}\n') + '\n}\n'
String queueSrc = fn('private boolean queueWork(', '\n// One thread at a time')
String filterKeySrc = fn('private String filterKey', '\n}\n') + '\n}\n'
String dedupeSrc = fn('private boolean isDuplicate', '// ====')
String limitSrc = fn('static int perMinuteLimit', '\n}\n') + '\n}\n'

String host = """
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
class H {
${fields}
    Map app = [id: 7]
    long clock = 1000000L
    Closure pass = { ConcurrentLinkedQueue<Map> q -> }
    long now() { clock }
    void logDebug(String m) {}
    Map atomicState = [:]
    List warnings = []
    void logWarn(String m) { warnings << m }
    void drainPass(ConcurrentLinkedQueue<Map> q) { pass.call(q) }
    List scheduled = []
    void runInMillis(long ms, String handler) { scheduled << [ms, handler] }
${filterKeySrc}
${drainSrc}
${queueSrc}
${dedupeSrc}
${limitSrc}
}
return H
"""
Class H = new GroovyShell().parse(host).run()
def newHost = {
    [H.RECENT_EVENTS, H.EVENTS_THIS_MINUTE, H.WORK, H.DRAINING, H.WORK_SIZE, H.CONTROL, H.COUNTS, H.COUNTS_SINCE, H.NAMES_WORK]*.clear()
    H.newInstance()
}

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

Map entry(String msg, String name = 'Dev') { [type: 'dev', level: 'error', name: name, msg: msg] }

// --- isDuplicate
t('same entry inside the window is a duplicate, after the window it is not') {
    def h = newHost(); Map f = [id: 1, dedupeWindow: 5]
    assert !h.isDuplicate(entry('boom'), f, 'b0')
    h.clock += 4000
    assert h.isDuplicate(entry('boom'), f, 'b0')
    h.clock += 2000          // 6 s after the first sighting
    assert !h.isDuplicate(entry('boom'), f, 'b0')
}
t('a different message or device name is not a duplicate') {
    def h = newHost(); Map f = [id: 1, dedupeWindow: 5]
    assert !h.isDuplicate(entry('boom'), f, 'b0')
    assert !h.isDuplicate(entry('bang'), f, 'b0')
    assert !h.isDuplicate(entry('boom', 'Other'), f, 'b0')
}
t('the same line from another bridge is not a duplicate') {
    def h = newHost(); Map f = [id: 1, dedupeWindow: 5]
    assert !h.isDuplicate(entry('boom'), f, 'b0')
    assert !h.isDuplicate(entry('boom'), f, 'b1')
    assert h.isDuplicate(entry('boom'), f, 'b1')
}
t('window 0 turns dedupe off; a missing window takes the 5 s default') {
    def h = newHost()
    assert !h.isDuplicate(entry('x'), [id: 1, dedupeWindow: 0], 'b0')
    assert !h.isDuplicate(entry('x'), [id: 1, dedupeWindow: 0], 'b0')
    assert !h.isDuplicate(entry('y'), [id: 2], 'b0')
    assert h.isDuplicate(entry('y'), [id: 2], 'b0')
    h.clock += 5000
    assert !h.isDuplicate(entry('y'), [id: 2], 'b0')
}
t('each filter keeps its own history') {
    def h = newHost()
    assert !h.isDuplicate(entry('boom'), [id: 1, dedupeWindow: 5], 'b0')
    assert !h.isDuplicate(entry('boom'), [id: 2, dedupeWindow: 5], 'b0')
    assert h.isDuplicate(entry('boom'), [id: 1, dedupeWindow: 5], 'b0')
}
t('history is capped at MAX_DEDUPE_HISTORY, the oldest entries go first') {
    def h = newHost(); Map f = [id: 1, dedupeWindow: 3600]
    int cap = H.MAX_DEDUPE_HISTORY
    for (int i = 0; i < cap + 20; i++) { h.clock += 10; h.isDuplicate(entry("m${i}"), f, 'b0') }
    assert H.RECENT_EVENTS['7:1'].size() <= cap
    assert !h.isDuplicate(entry('m0'), f, 'b0')               // evicted, seen as new
    assert h.isDuplicate(entry("m${cap + 19}"), f, 'b0')      // newest kept
}

// --- isRateLimited
t('the limit-th event passes, the next is limited') {
    def h = newHost(); Map f = [id: 1, maxPerMinute: 3]
    assert !h.isRateLimited(f) && !h.isRateLimited(f) && !h.isRateLimited(f)
    assert h.isRateLimited(f)
    assert h.isRateLimited(f)
}
t('maxPerMinute 0 is no limit; a filter without one gets 30') {
    def h = newHost(); Map f = [id: 1, maxPerMinute: 0]
    500.times { assert !h.isRateLimited(f) }
    Map g = [id: 2]
    30.times { assert !h.isRateLimited(g) }
    assert h.isRateLimited(g)
}
t('counters are per filter') {
    def h = newHost()
    assert !h.isRateLimited([id: 1, maxPerMinute: 1])
    assert h.isRateLimited([id: 1, maxPerMinute: 1])
    assert !h.isRateLimited([id: 2, maxPerMinute: 1])
}

// --- drain
t('threads that find a drainer leave; never two drainers; nothing left after the last caller returns') {
    def h = newHost()
    AtomicInteger inPass = new AtomicInteger(), maxIn = new AtomicInteger(), done = new AtomicInteger()
    h.pass = { q ->
        int n = inPass.incrementAndGet()
        maxIn.accumulateAndGet(n, { a, b -> Math.max(a, b) })
        Map item
        while ((item = h.pollMatch(q)) != null) { Thread.sleep(1); done.incrementAndGet() }
        inPass.decrementAndGet()
    }
    int threads = 16, each = 25
    CountDownLatch go = new CountDownLatch(1)
    def q = h.workQueue('7')
    List<Thread> ts = (1..threads).collect { int tn ->
        Thread.start {
            go.await()
            each.times { i -> assert h.queueWork([kind: 'match', n: "${tn}-${i}"]); h.drain() }
        }
    }
    go.countDown()
    ts*.join()
    assert maxIn.get() == 1 : "drainers at once: ${maxIn.get()}"
    assert q.isEmpty() : "left in queue: ${q.size()}"
    assert done.get() == threads * each : "processed ${done.get()} of ${threads * each}"
    assert H.DRAINING.isEmpty()
    assert H.WORK_SIZE['7'].get() == 0
}
t('an item added after the drainer\'s last poll is picked up by the drainer (re-check after release)') {
    def h = newHost()
    List seen = []
    int calls = 0
    def q = H.WORK.computeIfAbsent('7', { k -> new java.util.concurrent.ConcurrentLinkedQueue<Map>() } as java.util.function.Function)
    h.pass = { qq ->
        Map item
        while ((item = qq.poll()) != null) seen << item.n
        if (calls++ == 0) {
            // another thread queues work and calls drain() while this one still holds the drain
            Thread.start { qq.add([n: 'late']); h.drain() }.join()
        }
    }
    q.add([n: 'first'])
    h.drain()
    assert seen == ['first', 'late'] : "seen ${seen}"
    assert q.isEmpty()
}
t('drain with no queue or an empty queue does nothing and takes no lock') {
    def h = newHost()
    boolean ran = false
    h.pass = { qq -> ran = true }
    h.drain()
    H.WORK.put('7', new java.util.concurrent.ConcurrentLinkedQueue<Map>())
    H.CONTROL.put('7', new java.util.concurrent.ConcurrentHashMap<String, Object>())
    h.drain()
    assert !ran
    assert H.DRAINING.isEmpty()
}
t('the drain lock is released when a pass throws') {
    def h = newHost()
    def q = H.WORK.computeIfAbsent('7', { k -> new java.util.concurrent.ConcurrentLinkedQueue<Map>() } as java.util.function.Function)
    q.add([n: 1])
    h.pass = { qq -> qq.poll(); throw new IllegalStateException('boom') }
    try { h.drain() } catch (IllegalStateException e) {}
    assert H.DRAINING.isEmpty()
}

t('a drainer past DRAIN_BUDGET_MS lets go and schedules drainLater for what is left') {
    def h = newHost()
    def q = h.workQueue('7')
    5.times { i -> h.queueWork([kind: 'match', n: i]) }
    int passes = 0
    h.pass = { qq -> passes++; h.pollMatch(qq); h.clock += H.DRAIN_BUDGET_MS }   // one item, then the budget is gone
    h.drain()
    assert passes == 1 : "passes ${passes}"
    assert H.WORK_SIZE['7'].get() == 4
    assert h.scheduled == [[H.DRAIN_HANDOFF_MS, 'drainLater']]
    assert H.DRAINING.isEmpty()
}
t('a drainer that empties the queue within its budget schedules nothing') {
    def h = newHost()
    5.times { i -> h.queueWork([kind: 'match', n: i]) }
    h.pass = { qq -> while (h.pollMatch(qq) != null) h.clock += 10 }
    h.drain()
    assert H.WORK_SIZE['7'].get() == 0 && h.scheduled.isEmpty()
}
t('a drainer out of budget with nothing left schedules nothing') {
    def h = newHost()
    h.queueWork([kind: 'match', n: 0])
    h.pass = { qq -> h.pollMatch(qq); h.clock += 5 * H.DRAIN_BUDGET_MS }
    h.drain()
    assert h.scheduled.isEmpty()
}

// --- queues
t('matched lines past MAX_MATCH_ITEMS are dropped, newest first, and counted per bridge and filter') {
    def h = newHost()
    int cap = H.MAX_MATCH_ITEMS
    cap.times { i -> assert h.queueWork([kind: 'match', n: i, bridgeDni: 'b1', filterIds: ['1']]) }
    assert !h.queueWork([kind: 'match', n: 'x', bridgeDni: 'b2', filterIds: ['1', '2']])
    assert !h.queueWork([kind: 'match', n: 'y', bridgeDni: 'b2', filterIds: ['2']])
    def q = H.WORK['7']
    assert q.size() == cap && H.WORK_SIZE['7'].get() == cap && q.peek().n == 0
    assert H.COUNTS['7'] == ['e.workDropped': 2L, 'b:b2:workDropped': 2L, 'f:1:workDropped': 1L, 'f:2:workDropped': 2L]
    h.pollMatch(q)
    assert h.queueWork([kind: 'match', n: 'z', bridgeDni: 'b1', filterIds: ['1']])   // room again
    assert H.WORK_SIZE['7'].get() == cap
}
t('control work never takes a match slot, and repeats merge: one tick, the latest prune, the latest peers per bridge') {
    def h = newHost()
    H.MAX_MATCH_ITEMS.times { h.queueWork([kind: 'match', bridgeDni: 'b', filterIds: []]) }
    500.times { assert h.queueWork([kind: 'tick']) }
    h.queueWork([kind: 'prune', keep: ['a']]); h.queueWork([kind: 'prune', keep: ['b']])
    h.queueWork([kind: 'peers', dni: 'd1', peers: [apps: ['1']]]); h.queueWork([kind: 'peers', dni: 'd1', peers: null])
    h.queueWork([kind: 'peers', dni: 'd2', peers: [apps: ['2']]])
    Map c = H.CONTROL['7']
    assert c.keySet() == ['tick', 'prune', 'peers|d1', 'peers|d2'] as Set
    assert c.prune == ['b'] as Set && c['peers|d1'] == [peers: null] && c['peers|d2'].peers.apps == ['2']
    assert !H.COUNTS['7']
}
t('POST results merge per URL: counts, a stop status sticks, the last result decides') {
    def h = newHost()
    h.queueWork([kind: 'post', url: 'u1', ok: false, status: 500, reason: 'HTTP 500', retryAfter: 30L])
    h.queueWork([kind: 'post', url: 'u1', ok: false, status: 404, reason: 'HTTP 404'])
    h.queueWork([kind: 'post', url: 'u1', ok: true, status: 200])
    h.queueWork([kind: 'post', url: 'u2', ok: false, status: 503, reason: 'HTTP 503', retryAfter: 60L])
    Map u1 = H.CONTROL['7']['post|u1'], u2 = H.CONTROL['7']['post|u2']
    assert u1.ok == 1 && u1.failed == 2 && u1.stop && u1.lastOk && u1.reason == 'HTTP 404'
    assert u2.failed == 1 && !u2.stop && !u2.lastOk && u2.retryAfter == 60L
}
t('POST results merged from many threads lose none') {
    def h = newHost()
    CountDownLatch go = new CountDownLatch(1)
    List<Thread> ts = (1..8).collect { Thread.start { go.await(); 500.times { h.queueWork([kind: 'post', url: 'u', ok: false, status: 500]) } } }
    go.countDown(); ts*.join()
    assert H.CONTROL['7']['post|u'].failed == 4000
}
t('a clearAliases drops alias reads still waiting; reads after it stay; reads are capped') {
    def h = newHost()
    h.queueWork([kind: 'names', names: ['a']])
    h.queueWork([kind: 'clearAliases'])
    h.queueWork([kind: 'names', names: ['b']])
    assert H.NAMES_WORK['7']*.names == [['b']]
    (H.MAX_NAMES_WORK - 1).times { assert h.queueWork([kind: 'names', names: []]) }
    assert !h.queueWork([kind: 'names', names: []])
    assert h.warnings.size() == 1
}
t('drain runs a pass for control work alone') {
    def h = newHost()
    int passes = 0
    h.pass = { qq -> passes++; H.CONTROL['7'].clear() }
    h.queueWork([kind: 'tick'])
    h.drain()
    assert passes == 1 && H.DRAINING.isEmpty()
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
