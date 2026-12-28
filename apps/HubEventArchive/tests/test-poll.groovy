// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for HubEventArchive.groovy's list read and its File Manager calls: pollCallback
// moves the stored id mark only once the rows read are written, and a reply it cannot parse leaves the mark
// alone; readFile and writeFile make one attempt with no pause. The shipped functions run in a small host
// class; the buffer, flush, File Manager and logging are stubs.
// Run: groovy apps/HubEventArchive/tests/test-poll.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field String src = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '../HubEventArchive.groovy').text

String fn(String signature) {
    int a = src.indexOf(signature)
    assert a >= 0 : "${signature} not found"
    int b = src.indexOf('\n}\n', a)
    return src.substring(a, b + 3)
}

String host = """
import java.nio.file.NoSuchFileException
import java.text.SimpleDateFormat
class H {
    Map state = [:]
    long clock = 1000L
    List<Map> buffered = []
    boolean writeFails = false
    List<String> warns = []
    int downloads = 0, uploads = 0, pauses = 0
    Exception downloadError = null, uploadError = null
    long now() { clock }
    void logWarn(String m) { warns << m }
    void logDebug(String m) {}
    String maskSecrets(String s) { s }
    boolean addRow(Long id, long at, String source, String name, String value, String unit, String desc, String type) {
        if (buffered.any { it.i == id }) return false
        buffered << [i: id, t: at]
        true
    }
    List<Map> queue(String s) { buffered }
    void flush() { if (!writeFails) buffered.clear() }
    byte[] downloadHubFile(String n) { downloads++; if (downloadError) throw downloadError; 'x'.getBytes('UTF-8') }
    void uploadHubFile(String n, byte[] b) { uploads++; if (uploadError) throw uploadError }
    void pauseExecution(long ms) { pauses++ }
${fn('void pollCallback(')}
${fn('static long listTime(')}
${fn('private String readFile(')}
${fn('private boolean writeFile(')}
}
return H
"""
def H = new GroovyShell().parse(host).run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

class Resp {
    Object json
    boolean hasError() { false }
    int getStatus() { 200 }
    Object getJson() { json instanceof Closure ? json.call() : json }
}
List<Map> rows(long... ids) { ids.collect { long id -> [id: id, date: '2026-12-28T10:00:00.000-0500', name: 'n', value: 'v'] } }

// --- the id mark
t('a list whose rows are written moves the mark to the newest id') {
    def h = H.newInstance()
    h.pollCallback(new Resp(json: rows(5L, 7L, 6L)), [stream: 'location'])
    assert h.state.highId == [location: 7L]
    assert h.state.lastPoll.location == 1000L
}
t('a list whose write failed leaves the mark, so the rows are read again after a restart') {
    def h = H.newInstance()
    h.state.highId = [location: 4L]
    h.writeFails = true
    h.pollCallback(new Resp(json: rows(5L, 7L)), [stream: 'location'])
    assert h.state.highId == [location: 4L]
    h.buffered.clear()                 // a restart empties the buffer
    h.writeFails = false
    h.pollCallback(new Resp(json: rows(5L, 7L)), [stream: 'location'])
    assert h.state.highId == [location: 7L]
}

// --- a reply that cannot be parsed
t('a row with a bad date ends the read with a warning, and keeps the mark') {
    def h = H.newInstance()
    h.state.highId = [hub: 2L]
    List<Map> r = rows(3L, 4L)
    r[1].date = 'yesterday'
    h.pollCallback(new Resp(json: r), [stream: 'hub'])
    assert h.state.highId == [hub: 2L]
    assert h.state.lastPollError?.startsWith('hub: ')
    assert h.warns.any { it.contains('hub list') }
}
t('a reply that is not JSON ends the read with a warning') {
    def h = H.newInstance()
    h.pollCallback(new Resp(json: { throw new IllegalArgumentException('not JSON') }), [stream: 'location'])
    assert h.state.highId == null && h.state.lastPoll == null
    assert h.warns.any { it.contains('location list') && it.contains('not JSON') }
}

// --- File Manager calls
t('a failed write is tried once, with no pause') {
    def h = H.newInstance()
    h.uploadError = new IOException('full')
    assert !h.writeFile('f', 'x')
    assert h.uploads == 1 && h.pauses == 0 && h.warns.size() == 1
}
t('a failed read is tried once, with no pause, and throws') {
    def h = H.newInstance()
    h.downloadError = new IOException('busy')
    try { h.readFile('f'); assert false : 'no throw' } catch (IOException ignored) { }
    assert h.downloads == 1 && h.pauses == 0
}
t('a missing file reads as null') {
    def h = H.newInstance()
    h.downloadError = new java.nio.file.NoSuchFileException('f')
    assert h.readFile('f') == null
}

println "\n${pass} passed, ${fail} failed"
if (fail) System.exit(1)
