// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for what LogMonitor.groovy could not deliver and its log file: the static
// block between "Everything from here to "End of losses"" and "// End of losses" runs as shipped
// (CSV rows, cutting the file to its size limit, the main-page notes), and appendToFile with
// fileLoss and fileShared runs against a stubbed File Manager: a file that could not be read is never
// written over, and a file something else also writes is reported.
// Run: groovy apps/LogMonitor/tests/test-losses.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field String src = new File(new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '..'), 'LogMonitor.groovy').text

String block(String startMarker, String endMarker) {
    int a = src.indexOf(startMarker)
    int b = src.indexOf(endMarker, a)
    assert a > 0 && b > a : "${startMarker} not found"
    return src.substring(a, b).readLines().collect { it.replaceFirst(/^@Field /, '') }.join('\n')
}
// A whole method, from its signature to the closing brace at the start of a line.
String fn(String signature) {
    int a = src.indexOf(signature)
    assert a >= 0 : "${signature} not found"
    int b = src.indexOf('\n}\n', a)
    return src.substring(a, b + 3)
}
String fieldLine(String name) {
    String l = src.readLines().find { it =~ /^@Field static final .* ${name}\b/ }
    assert l : "${name} not found"
    return l.replace('@Field ', '')
}

String host = """
import java.util.regex.Pattern
import java.util.concurrent.ConcurrentHashMap
class H {
${block('// Everything from here to "End of incidents"', '// End of incidents')}
${block('// Everything from here to "End of losses"', '// End of losses')}
${fieldLine('LOSS_WARNED')}
${fieldLine('PATTERN_WARN_INTERVAL_MS')}
${fieldLine('MATCH_LIMIT_MS')}
    Map app = [id: 7]
    Map settings = [:]
    long clock = 1000000L
    Map files = [:]            // name -> String content
    Closure readError = null   // returns an exception to throw from downloadHubFile, or null
    Closure writeError = null
    List<String> warns = []
    Map counts = [:]
    void count(String n, long k = 1L) { counts[n] = ((counts[n] ?: 0L) as long) + k }
    long counted(String n) { (counts[n] ?: 0L) as long }
    long now() { clock }
    void logWarn(String m) { warns << m }
    String maskSecrets(String s) { s }
    byte[] downloadHubFile(String n) {
        Exception e = readError?.call()
        if (e) throw e
        if (!files.containsKey(n)) throw new java.nio.file.NoSuchFileException(n)
        return (files[n] as String).getBytes('UTF-8')
    }
    void uploadHubFile(String n, byte[] b) {
        Exception e = writeError?.call()
        if (e) throw e
        files[n] = new String(b, 'UTF-8')
    }
${fn('static boolean warnDue(')}
${fn('static String classifyFileRead(')}
${fn('private void appendToFile(')}
${fn('private void fileLoss(')}
${fn('private void fileShared(')}
${fn('static long rowCount(')}
}
return H
"""
Class H = new GroovyShell().parse(host).run()
def newHost = { H.LOSS_WARNED.clear(); H.newInstance() }
Map rt() { [fileErrors: new java.util.concurrent.ConcurrentHashMap()] }
TimeZone utc = TimeZone.getTimeZone('UTC')

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

// --- CSV rows and the size limit
t('a CSV field doubles quotes and puts line breaks as spaces') {
    assert H.csvField('say "hi"\r\nthen\nbye') == '"say ""hi"" then bye"'
    assert H.csvField(null) == '""'
}
t('under the limit the rows are appended as they are') {
    assert H.keepTail("a\n", "b\n", 100) == "a\nb\n"
}
t('past the limit the oldest rows go, cut at a line start') {
    String rows = (1..10).collect { "row${it}\n" }.join()     // 5 or 6 characters each
    String kept = H.keepTail(rows, "row11\n", 20)
    assert kept.length() <= 20 && kept.endsWith("row11\n")
    assert kept == "row9\nrow10\nrow11\n"
}
t('a cut that falls on a line end keeps the next row whole') {
    assert H.keepTail("aaaa\n", "bbbb\n", 5) == "bbbb\n"
}
t('a pass\'s buffer for one file keeps its newest rows within the size, and says how many went') {
    StringBuilder sb = new StringBuilder((1..10).collect { "row${it}\n" }.join())   // 51 characters
    assert H.trimRows(sb, 100) == 0L && sb.length() == 51
    assert H.trimRows(sb, 20) == 7L && sb.toString() == "row8\nrow9\nrow10\n"
    StringBuilder one = new StringBuilder("x" * 50 + "\n")
    assert H.trimRows(one, 10) == 1L && one.length() == 0
}
t('a single row longer than the limit leaves an empty file') {
    assert H.keepTail("", "x" * 50 + "\n", 10) == ""
}

// --- appendToFile against a stubbed File Manager
t('a missing file is created with the rows') {
    def h = newHost(); Map r = rt()
    h.appendToFile(r, 'lm.csv', "a\n")
    assert h.files['lm.csv'] == "a\n" && r.fileErrors.isEmpty()
    assert h.counts == ['file:lm.csv:rows': 1L, 'file:lm.csv:written': 1L]
}
t('rows are appended to the existing file') {
    def h = newHost(); Map r = rt()
    h.files['lm.csv'] = "a\n"
    h.appendToFile(r, 'lm.csv', "b\n")
    assert h.files['lm.csv'] == "a\nb\n"
}
t('a read error leaves the file as it was and counts the loss') {
    def h = newHost(); Map r = rt()
    h.files['lm.csv'] = "months of rows\n"
    h.readError = { new java.nio.file.AccessDeniedException('lm.csv') }
    h.appendToFile(r, 'lm.csv', "new\n")
    h.appendToFile(r, 'lm.csv', "newer\n")
    assert h.files['lm.csv'] == "months of rows\n"
    assert r.fileErrors['lm.csv'].count == 2
    assert r.fileErrors['lm.csv'].reason.contains('could not be read')
    assert h.warns.size() == 1     // one warn an hour per file
    assert h.counts == ['file:lm.csv:rows': 2L, 'file:lm.csv:lostReadFailed': 2L]
}
t('a failed write counts the loss') {
    def h = newHost(); Map r = rt()
    h.writeError = { new java.nio.file.FileSystemException('lm.csv') }
    h.appendToFile(r, 'lm.csv', "a\n")
    assert r.fileErrors['lm.csv'].count == 1 && r.fileErrors['lm.csv'].reason.contains('write failed')
    assert h.counts == ['file:lm.csv:rows': 1L, 'file:lm.csv:lostWriteFailed': 1L]
}
t('rows of one write that do not fit the size setting are counted as cut') {
    def h = newHost(); Map r = rt()
    h.settings.logFileMaxKb = 1
    h.appendToFile(r, 'lm.csv', ("y" * 99 + "\n") * 15)       // 1,500 characters, 10 rows fit in 1 KB
    assert h.counts['file:lm.csv:rows'] == 15L
    assert h.counts['file:lm.csv:written'] == 10L && h.counts['file:lm.csv:cutBySize'] == 5L
}
t('rowCount counts line ends') {
    assert H.rowCount('') == 0L && H.rowCount('a') == 0L && H.rowCount('a\nb\n') == 2L
}
t('the file is kept under the size setting, 512 KB by default') {
    def h = newHost(); Map r = rt()
    h.files['lm.csv'] = ("x" * 99 + "\n") * 6000                 // 600,000 characters
    h.appendToFile(r, 'lm.csv', "last\n")
    assert h.files['lm.csv'].length() <= 512 * 1024 && h.files['lm.csv'].endsWith("last\n")
    h.settings.logFileMaxKb = 16
    h.appendToFile(r, 'lm.csv', "later\n")
    assert h.files['lm.csv'].length() <= 16 * 1024 && h.files['lm.csv'].startsWith("x")
}

// --- a file something else writes too (finding 9)
t('no other writer: nothing to compare yet, or the file still ends with what this app wrote') {
    assert H.otherWriter('a\nb\n', null) == null
    assert H.otherWriter('a\nb\n', 'b\n') == null
    assert H.otherWriter('a\nb\n', '') == null
}
t('rows after ours are appended; our rows missing are replaced') {
    assert H.otherWriter('ours\ntheirs\n', 'ours\n') == 'appended'
    assert H.otherWriter('theirs only\n', 'ours\n') == 'replaced'
}
t('another app appending to the file between two writes is reported once an hour and kept') {
    def h = newHost(); Map r = rt()
    h.appendToFile(r, 'lm.csv', "row1\n")
    assert r.fileShared == null
    h.files['lm.csv'] += "other app row\n"
    h.appendToFile(r, 'lm.csv', "row2\n")
    assert h.files['lm.csv'] == "row1\nother app row\nrow2\n"
    assert r.fileShared['lm.csv'].count == 1 && r.fileShared['lm.csv'].kind == 'appended'
    h.files['lm.csv'] = "replaced by the other app\n"
    h.appendToFile(r, 'lm.csv', "row3\n")
    assert r.fileShared['lm.csv'].count == 2 && r.fileShared['lm.csv'].kind == 'replaced'
    assert h.warns.size() == 1
}
t('a file deleted between writes is not another writer') {
    def h = newHost(); Map r = rt()
    h.appendToFile(r, 'lm.csv', "row1\n")
    h.files.remove('lm.csv')
    h.appendToFile(r, 'lm.csv', "row2\n")
    assert r.fileShared == null && h.files['lm.csv'] == "row2\n"
}
t('a failed write forgets the tail, so the next read is not taken for another writer') {
    def h = newHost(); Map r = rt()
    h.appendToFile(r, 'lm.csv', "row1\n")
    h.writeError = { new java.nio.file.FileSystemException('lm.csv') }
    h.appendToFile(r, 'lm.csv', "row2\n")
    h.writeError = null
    h.appendToFile(r, 'lm.csv', "row3\n")
    assert r.fileShared == null
}
t('the shared-file line names the file, the count and what was seen') {
    List l = H.fileSharedLines(['lm.csv': [count: 2L, at: 0L, kind: 'replaced']], 60000L, utc)
    assert l.size() == 1 && l[0].startsWith('<b>lm.csv: written by something else too</b> (2×, last 00:00: rows this app wrote were gone)')
}

// --- main-page notes
t('a slow filter shows its time and the lines skipped under the limit') {
    assert H.slowPatternNote(null) == ''
    assert H.slowPatternNote([ms: 180L, timeouts: 0L]) == '<b>patterns took 180 ms on one line, so each line now gets at most 250 ms</b> (saving the filter lifts the limit)'
    assert H.slowPatternNote([ms: 180L, timeouts: 2L]).contains('; 2 lines took longer and were skipped')
}
t('the filter note names held-back lines, and whether incidents count them') {
    assert H.filterLossNote(0, true) == ''
    assert H.filterLossNote(12, true) == '<b>12 held back by dedupe or the rate limit (counted in incidents)</b>'
    assert H.filterLossNote(12, false) == '<b>12 held back by dedupe or the rate limit</b>'
}
t('one line per file that lost rows') {
    List l = H.fileLossLines(['lm.csv': [count: 3L, at: 0L, reason: 'the write failed (x)']], 60000L, utc)
    assert l == ['<b>lm.csv: 3 writes lost</b>, last 00:00: the write failed (x)']
}
t('an exception text in a file-loss line is shown as text, not as markup') {
    List l = H.fileLossLines(['lm.csv': [count: 1L, at: 0L, reason: 'the write failed (<b>x</b>)']], 60000L, utc)
    assert l == ['<b>lm.csv: 1 write lost</b>, last 00:00: the write failed (&lt;b&gt;x&lt;/b&gt;)']
}
t('the bridge note shows an open gap and the closed ones') {
    assert H.gapNote(null, 0L, utc) == ''
    assert H.gapNote([gaps: 0], 0L, utc) == ''
    assert H.gapNote([gaps: 2, downMs: 150000L], 0L, utc) == '<b>2 gaps (3 min without logs)</b>'
    assert H.gapNote([gaps: 1, downMs: 60000L, downSince: 0L], 60000L, utc) == '<b>no logs since 00:00, 1 gap (1 min without logs)</b>'
}
t('loginNote: a bridge whose login is rejected shows since when; none shows nothing') {
    assert H.loginNote(null, 0L, utc) == ''
    assert H.loginNote(3600000L, 7200000L, utc) == '<b>login rejected since 01:00</b>'
}
t('bridgeLoginText: the first notice says what to fix, the daily one since when, the last one the gap') {
    String first = H.bridgeLoginText('cottage', [kind: 'first', host: '10.0.0.2', since: 3600000L], 3600000L, utc)
    assert first.contains('cottage') && first.contains('10.0.0.2') && first.contains('rejected the username or password')
    assert first.contains('retries every hour')
    assert H.bridgeLoginText('b', [kind: 'remind', host: 'h', since: 3600000L], 7200000L, utc) ==
        "Log Monitor: bridge b still can't log in to h (since 01:00); its logs are not watched."
    assert H.bridgeLoginText('b', [kind: 'recovered', host: 'h', since: 3600000L], 7200000L, utc) ==
        'Log Monitor: bridge b logs in to h again; its logs were not watched from 01:00 to 02:00.'
    assert H.bridgeLoginText('b', [kind: 'other', host: 'h', since: 0L], 0L, utc) == null
    assert first.length() < 1000
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
