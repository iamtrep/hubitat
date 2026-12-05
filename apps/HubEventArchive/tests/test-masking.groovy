// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for HubEventArchive.groovy: its masking block must equal Log Monitor's, whose
// tests cover it, and the event-specific rules are tested here.
// Run: groovy apps/HubEventArchive/tests/test-masking.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
File here = new File(getClass().protectionDomain.codeSource.location.path).parentFile
String src = new File(here, '../HubEventArchive.groovy').text
String other = new File(here, '../../LogMonitor/LogMonitor.groovy').text

String block(String s) {
    int from = s.indexOf('// Masking\n')
    int to = s.indexOf('// End of masking')
    assert from > 0 && to > from : 'masking section not found'
    return s.substring(from, to)
}
String method(String s, String start) {
    int from = s.indexOf(start)
    assert from > 0 : start
    int end = s.indexOf('\n}\n', from)
    return s.substring(from, end + 3)
}

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}: ${e.message}" } }

String code = block(src).replaceAll(/(?m)^@Field /, '') + method(src, 'static Map maskEvent(') + method(src, 'static boolean isExcluded(') +
        method(src, 'static boolean flushDue(') +
        'static final int MAX_FIELD = 1000\n' + method(src, 'static String clip(') + method(src, 'static boolean hasDarkMode(') +
        method(src, 'static Map<String, Integer> addCounts(') + method(src, 'static String shownBytes(') + method(src, 'static Map fileCheck(')
def M = new GroovyShell().parse("import java.util.regex.Matcher\nimport java.util.regex.Pattern\nclass M {\n${code}\n}\nreturn M").run()

String B = '•' * 8
String KEY = 'k9Xq2LmP7vR4tY8wZ3nB'   // test value, not a real key

t('the masking block is Log Monitor\'s') { assert block(src) == block(other) }

t('a secret-named variable is masked in its value and description') {
    Map r = M.maskEvent('variable:apiKey', KEY, null, "Variable 'apiKey' set to ${KEY}".toString())
    assert r.v == "${B}Z3nB".toString()
    assert r.d == "Variable 'apiKey' set to ${B}Z3nB".toString()
}
t('a password-named value shows no end characters') {
    Map r = M.maskEvent('variable:gate_password', 'hunter2', null, 'Set to hunter2')
    assert r.v == B && r.d == "Set to ${B}".toString()
}
t('a plain variable stays readable') {
    Map r = M.maskEvent('variable:season', 'winter', null, "Variable 'season' set to winter")
    assert r.v == 'winter' && r.d == "Variable 'season' set to winter"
}
t('a token inside text in any field is masked') {
    String url = "http://example.com/x?access_token=${KEY}".toString()
    Map r = M.maskEvent('zz', url, null, "called ${url}".toString())
    assert !r.v.contains(KEY) && !r.d.contains(KEY)
}
t('a key=value in an event name is masked') {
    assert !(M.maskEvent("probe password=${KEY}".toString(), 'x', null, null).n as String).contains(KEY)
}
t('empty fields pass through') {
    Map r = M.maskEvent('sunriseSunsetUpdated', '', null, null)
    assert r.v == '' && r.u == null && r.d == null
}
t('masking before clipping leaves no part of a token') {
    String text = ('x' * 990) + " access_token=${KEY}"
    String stored = M.clip(M.maskEvent('zz', text, null, null).v as String)
    assert !stored.contains(KEY.substring(0, 6))
}
t('exclude list: exact, prefix, separators, none') {
    String list = 'sunset, variable:hydro_*\nzz custom'
    assert M.isExcluded('sunset', list) && M.isExcluded('variable:hydro_next', list) && M.isExcluded('zz custom', list)
    assert !M.isExcluded('sunsetTime', list) && !M.isExcluded('variable:season', list) && !M.isExcluded('sunset', null)
}

t('dark mode by firmware') {
    ['2.5.3.111': true, '2.5.3.100': true, '2.6.0.1': true, '3.0.0.1': true, '2.5.2.139': false, '2.4.9.1': false, '': false].each { v, want ->
        assert M.hasDarkMode(v) == want : v
    }
    assert !M.hasDarkMode(null)
}

t('an unterminated quoted value with many escape pairs is masked in bounded time') {
    // Each of the two quoted patterns used to take about 2x longer per pair on these inputs.
    ['"a":"' + ('\\q' * 40), 'a="' + ('\\q' * 40), "a='" + ('\\q' * 40)].each { String text ->
        long t0 = System.nanoTime()
        M.maskSecrets(text)
        long ms = (System.nanoTime() - t0).intdiv(1000000L)
        assert ms < 1000 : "${ms} ms for ${text.take(8)}"
    }
}
t('a quoted value with escaped quotes is still masked whole') {
    String text = 'password="ab\\"cd" tail'
    assert !M.maskSecrets(text).contains('cd"')
}
t('flush on an event: full buffer, and the write back-off') {
    assert M.flushDue(100, 100, 5000L, null)
    assert !M.flushDue(99, 100, 5000L, null)
    assert !M.flushDue(150, 100, 5000L, 8000L)   // a write failed; wait
    assert M.flushDue(150, 100, 8000L, 8000L)
}

t('skipped counts add up; a new name past the cap is not counted') {
    assert M.addCounts([ssdpTerm: 5], [ssdpTerm: 2, sunset: 1], 100) == [ssdpTerm: 7, sunset: 1]
    assert M.addCounts([a: 1], [a: 1, b: 1], 1) == [a: 2]
    assert M.addCounts(null, [a: 3], 100) == [a: 3]
}
t('sizes read like File Manager') {
    assert M.shownBytes(0L) == '1 KB' && M.shownBytes(36283L) == '36 KB'
    assert M.shownBytes(906000L) == '906 KB' && M.shownBytes(28512345L) == '28.5 MB'
}
t('file check: missing files and another install\'s files') {
    String tok = 'a2f0'
    List<String> present = ['hubeventarchive-a2f0-hub-000008.jsonl', 'hubeventarchive-ui.html',
                            'hubeventarchive-b7c1-location-000001.jsonl', 'hubeventarchive-a2f0-location-000001.jsonl', 'other.txt']
    List<String> expected = ['hubeventarchive-a2f0-hub-000004.jsonl', 'hubeventarchive-a2f0-hub-000008.jsonl', 'hubeventarchive-a2f0-location-000001.jsonl']
    Map r = M.fileCheck(present, expected, tok)
    assert r.missing == ['hubeventarchive-a2f0-hub-000004.jsonl']
    assert r.stray == ['hubeventarchive-b7c1-location-000001.jsonl']
    assert M.fileCheck([], [], tok) == [missing: [], stray: []]
}

println "${pass} passed, ${fail} failed"
if (fail) System.exit(1)
