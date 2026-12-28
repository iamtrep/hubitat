// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
// Extraction test: loads notesUpdateSucceeded() and handleUpdateResponse() from the shipped source and checks
// that a refused notes update (200 with a failure body) is not stamped as done, and that escapeHtml() escapes.
// Run: groovy apps/tests/test-battery-change-logger-notes-reply.groovy      (no hub)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field File src = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '../BatteryChangeLogger.groovy')
@Field String text = src.text
String grab(String head) {
    int from = text.indexOf(head)
    assert from > 0 : head + ' not found in ' + src
    return text.substring(from, text.indexOf('\n}\n', from) + 3)
}
String stubs = '''
    List stamped = []
    List warns = []
    void updateNotesStatus(deviceId, long entryId, boolean ok) { stamped << ok }
    void logWarn(String m) { warns << m }
    void logInfo(String m) {}
    void logDebug(String m) {}
    void logNet(String m) {}
'''
def C = new GroovyShell().parse("class C {\n${stubs}\n${grab('static boolean notesUpdateSucceeded')}\n${grab('void handleUpdateResponse')}\n${grab('private static String escapeHtml')}\n}\nreturn C").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }
def resp = { int st, String body -> [getStatus: { -> st }, hasError: { -> false }, getData: { -> body }, getErrorMessage: { -> "" }, getErrorData: { -> null }] }
Map data = [deviceId: "5", entryId: 1L, deviceLabel: "L", notes: "n"]

t('200 success body is stamped done') {
    def a = C.newInstance(); a.handleUpdateResponse(resp(200, '{"status":"success"}'), data)
    assert a.stamped == [true]
}
t('200 failure body is not stamped done') {
    def a = C.newInstance(); a.handleUpdateResponse(resp(200, '{"status":"failure"}'), data)
    assert a.stamped == [false] && a.warns.size() == 1
}
t('200 with no body is not stamped done') {
    def a = C.newInstance(); a.handleUpdateResponse(resp(200, null), data)
    assert a.stamped == [false]
}
t('302 is still accepted') {
    def a = C.newInstance(); a.handleUpdateResponse(resp(302, null), data)
    assert a.stamped == [true]
}
t('escapeHtml') { assert C.escapeHtml('<i>"a" & \'b\'</i>') == '&lt;i&gt;&quot;a&quot; &amp; &#39;b&#39;&lt;/i&gt;' }

println "${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
