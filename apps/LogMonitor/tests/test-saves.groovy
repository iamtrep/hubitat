// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for what LogMonitor.groovy's drain saves: drainStateSnapshot (one key for the
// budget, held notifications, incidents and POST backoff), drainStateLoad (that key, or the three keys
// earlier versions wrote) and applyPeers (the peer map change the drain writes for a bridge).
// Run: groovy apps/LogMonitor/tests/test-saves.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
File dir = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '..')
String src = new File(dir, 'LogMonitor.groovy').text

String fn(String src, String signature) {
    int a = src.indexOf(signature)
    assert a >= 0 : "${signature} not found"
    int b = src.indexOf('\n}\n', a)
    return src.substring(a, b + 3)
}
def S = new GroovyShell().parse("class S {\n${fn(src, 'static Map drainStateSnapshot(')}\n${fn(src, 'static Map drainStateLoad(')}\n${fn(src, 'static Map applyPeers(')}\n}\nreturn S").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

Map rt() {
    [sent: [1000L, 2000L], held: ['3': [counts: ['a': 2], dropped: 1]], digestAt: 5000L,
     incidents: ['3|k': [count: 4, text: 'x']], backoff: ['enc': [failures: 2, until: 9000L]]]
}

t('the snapshot holds all four parts') {
    Map s = S.drainStateSnapshot(rt())
    assert s.notifyHold == [sent: [1000L, 2000L], held: ['3': [counts: ['a': 2], dropped: 1]], digestAt: 5000L]
    assert s.incidents == ['3|k': [count: 4, text: 'x']]
    assert s.httpBackoff == ['enc': [failures: 2, until: 9000L]]
}
t('the snapshot is a copy: changes in memory after it do not reach it') {
    Map r = rt()
    Map s = S.drainStateSnapshot(r)
    (r.sent as List) << 3000L
    ((r.held as Map)['3'].counts as Map)['b'] = 1
    (r.incidents as Map)['4|k'] = [count: 1]
    (r.backoff as Map).clear()
    assert s.notifyHold.sent == [1000L, 2000L] && s.notifyHold.held['3'].counts == ['a': 2]
    assert s.incidents.keySet() == ['3|k'] as Set && s.httpBackoff.size() == 1
}
t('a load reads the one key when it is there, and says nothing old is left') {
    Map saved = [notifyHold: [sent: [1L]], incidents: [:], httpBackoff: [:]]
    Map l = S.drainStateLoad(saved, [notifyHold: [sent: [9L]], incidents: null, httpBackoff: null])
    assert l.notifyHold.sent == [1L] && l.legacy == false
}
t('without the key, a load reads the keys earlier versions wrote and marks them for removal') {
    Map l = S.drainStateLoad(null, [notifyHold: [sent: [9L]], incidents: ['1|k': [count: 1]], httpBackoff: null])
    assert l.notifyHold.sent == [9L] && l.incidents.size() == 1 && l.httpBackoff == null && l.legacy == true
    assert S.drainStateLoad(null, [notifyHold: null, incidents: null, httpBackoff: null]).legacy == false
}
t('a snapshot loads back as itself') {
    Map s = S.drainStateSnapshot(rt())
    Map l = S.drainStateLoad(s, [:])
    assert l.notifyHold == s.notifyHold && l.incidents == s.incidents && l.httpBackoff == s.httpBackoff
}
t('applyPeers sets, replaces and removes one bridge, and returns null when nothing changes') {
    Map v = [apps: ['5'], notifiers: ['7']]
    Map all = S.applyPeers([:], 'b1', v)
    assert all == [b1: v]
    assert S.applyPeers(all, 'b1', [apps: ['5'], notifiers: ['7']]) == null
    Map two = S.applyPeers(all, 'b2', [apps: [], notifiers: []])
    assert two.keySet() == ['b1', 'b2'] as Set && all.keySet() == ['b1'] as Set   // the input is left alone
    assert S.applyPeers(two, 'b1', null) == [b2: [apps: [], notifiers: []]]
    assert S.applyPeers(two, 'b9', null) == null
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
