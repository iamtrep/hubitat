// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for LogMonitor.groovy's line accounting: accountingBalances (the four balances
// of the test plan's claim 1, from the app's and the bridges' counts) and balanceLine (the main page's
// line for one balance). The counts themselves are tested where they are made: test-routing (admission),
// test-drain (the matched-line queue), test-losses (file rows).
// Run: groovy apps/LogMonitor/tests/test-accounting.groovy      (no hub; ~2 s)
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
def S = new GroovyShell().parse("class S {\n${fn(src, 'static List<Map> accountingBalances(')}\n${fn(src, 'static String balanceLine(')}\n}\nreturn S").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

Map find(List<Map> rows, String scope, String name) { rows.find { it.scope == scope && it.name == name } }

Map settled = [
    'e.admitted': 100L, 'e.ownLine': 2L, 'e.noFilters': 0L, 'e.unmatched': 60L, 'e.matched': 35L, 'e.workDropped': 3L,
    'f:1:seen': 98L, 'f:1:noMatch': 60L, 'f:1:taken': 30L, 'f:1:limitedForIncident': 5L, 'f:1:limitedDropped': 3L,
    'f:1:workDropped': 3L, 'f:1:executed': 31L, 'f:1:itemFailed': 1L,
    'f:1:notifyOff': 0L, 'f:1:merged': 20L, 'f:1:held': 1L, 'f:1:sent': 10L,
    'f:1:postIssued': 26L, 'f:1:postOk': 25L, 'f:1:postFailed': 1L,
    'file:lm.csv:rows': 26L, 'file:lm.csv:written': 24L, 'file:lm.csv:cutBySize': 2L]
Map bridge = [received: 500L, notWatched: 380L, queueDropped: 10L, queueCleared: 5L, noType: 1L, ownDevice: 2L,
              passed: 100L, parseFailed: 2L, queued: 0L]

t('settled counts: every balance has nothing on its way') {
    List<Map> rows = S.accountingBalances(settled, [b1: bridge], ['1'], 0L)
    assert rows*.name == ['frames', 'lines', 'lines seen', 'to its outputs', 'notification', 'POSTs', 'rows']
    assert rows.every { it.pending == 0L } : rows.findAll { it.pending }.toString()
    assert find(rows, 'b:b1', 'frames').total == 500L && find(rows, 'e', 'lines').total == 100L
    assert find(rows, 'f:1', 'to its outputs').total == 35L
}
t('a line lost between two counters shows as on its way in exactly that balance') {
    Map c = settled + ['f:1:executed': 30L]           // one matched line that never finished
    List<Map> rows = S.accountingBalances(c, [b1: bridge], ['1'], 0L)
    assert find(rows, 'f:1', 'to its outputs').pending == 1L
    assert find(rows, 'f:1', 'notification').pending == -1L   // executed is also the notification total
    assert rows.findAll { it.pending }.size() == 2
}
t('frames still queued in the bridge are a part, not pending') {
    Map b = bridge + [received: 520L, queued: 20L]
    assert find(S.accountingBalances(settled, [b1: b], ['1'], 0L), 'b:b1', 'frames').pending == 0L
}
t('a POST not yet answered is pending; no POST balance for a filter that never posted') {
    Map c = settled + ['f:1:postIssued': 27L]
    assert find(S.accountingBalances(c, [:], ['1'], 0L), 'f:1', 'POSTs').pending == 1L
    Map none = settled.findAll { !(it.key as String).contains('post') }
    assert !find(S.accountingBalances(none, [:], ['1'], 0L), 'f:1', 'POSTs')
}
t('missing counters are 0, so a fresh install balances at 0 = 0') {
    List<Map> rows = S.accountingBalances([:], [:], ['1', '2'], 0L)
    assert rows.every { it.total == 0L && it.pending == 0L }
    assert rows.count { it.name == 'lines seen' } == 2
}
t('the main page line names the scope, the total, the non-zero parts and what is on its way') {
    List<Map> rows = S.accountingBalances(settled + ['e.admitted': 101L], [b1: bridge], ['1'], 1L)
    Map labels = ['b:b1': 'Local hub', 'f:1': 'all errors']
    assert S.balanceLine(find(rows, 'e', 'lines'), labels) ==
        "All bridges, lines: 101 = 2 Log Monitor's own, 60 no filter took, 35 matched, 3 dropped, outputs behind; <b>1 on its way</b>"
    assert S.balanceLine(find(rows, 'b:b1', 'frames'), labels).startsWith('Local hub, frames: 500 = 380 not watched, 10 dropped, queue full')
    assert S.balanceLine(find(rows, 'file:lm.csv', 'rows'), labels) == 'File lm.csv, rows: 26 = 24 written, 2 cut by the size limit'
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
