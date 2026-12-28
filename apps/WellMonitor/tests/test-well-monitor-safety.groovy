// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Extraction test: the emergency shutoff never gives up, resends slowly past the cap, and calls
// off only on a device that has it; a missing meter reading counts no volume; a missing CSV is
// no error; device names are escaped. Loads the functions from the shipped source and runs them
// with stubs.
// Run: groovy apps/WellMonitor/tests/test-well-monitor-safety.groovy      (no hub)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
File src = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '../WellMonitor.groovy')
@Field String text
text = src.text

String extract(String head) {
    int from = text.indexOf(head)
    assert from >= 0 : head + ' not found'
    int to = text.indexOf('\n}\n', from)
    if (head.startsWith('static String esc')) to = text.indexOf('\n', from) - 2
    return text.substring(from, to + 3)
}

C = new GroovyShell().parse("import groovy.transform.CompileStatic\nclass C {\n" +
    [extract('static String shutoffResendAction'), extract('static BigDecimal volumeDelta'), extract('static String esc(')].join('\n') +
    "\n}\nreturn C").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

// shutoffResendAction(attempts, max 10, every 10)
t('attempts up to the cap send') { assert (2..10).every { C.shutoffResendAction(it, 10, 10) == 'send' } }
t('past the cap: wait between slow resends') { assert C.shutoffResendAction(11, 10, 10) == 'wait' && C.shutoffResendAction(19, 10, 10) == 'wait' }
t('first slow resend logs the error') { assert C.shutoffResendAction(20, 10, 10) == 'slow-first' }
t('later slow resends are silent') { assert C.shutoffResendAction(30, 10, 10) == 'slow' }
t('one warning an hour') { assert C.shutoffResendAction(70, 10, 10) == 'slow-log' }
t('never gives up') { assert C.shutoffResendAction(100000, 10, 10) in ['slow', 'slow-log'] }

// volumeDelta(begin, end)
t('delta') { assert C.volumeDelta(100.0G, 112.5G) == 12.5G }
t('missing begin: no volume') { assert C.volumeDelta(null, 5000.0G) == 0.0G }
t('missing end: no volume') { assert C.volumeDelta(100.0G, null) == 0.0G }
t('meter went back: no volume') { assert C.volumeDelta(100.0G, 90.0G) == 0.0G }

// esc
t('names are escaped') { assert C.esc("<b>Pump & 'well'</b>") == '&lt;b&gt;Pump &amp; &#39;well&#39;&lt;/b&gt;' }
t('null is empty') { assert C.esc(null) == '' }

// retryShutoff and sendPumpOff with stubs
bodies = [extract('private void retryShutoff()'), extract('private void sendPumpOff()')].join('\n')
Map runRetry(Map pending, Object power, boolean hasOff) {
    List calls = []
    Map st = [shutoffPending: pending]
    String stubs = '''
BigDecimal currentPumpPower() { power }
void confirmShutoff(BigDecimal p) { calls << 'confirm'; state.remove('shutoffPending') }
void unschedule(String n) { calls << 'unschedule:' + n }
void logError(String m) { calls << 'error' }
void logWarn(String m) { calls << 'warn' }
void sendNotification(String m) { calls << 'notify' }
'''
    Binding bd = new Binding([calls: calls, state: st, power: power, powerOffThreshold: 10,
                              SHUTOFF_MAX_ATTEMPTS: 10, SHUTOFF_SLOW_RESEND_MINUTES: 10,
                              pumpSwitch: [hasCommand: { String c -> hasOff }, off: { calls << 'off' }, displayName: 'Pump']])
    String helper = "String shutoffResendAction(int a, int m, int s) { C.shutoffResendAction(a, m, s) }\n"
    bd.setVariable('C', C)
    new GroovyShell(bd).evaluate(bodies + stubs + helper + 'retryShutoff()')
    return [calls: calls, state: st]
}

t('at the cap the shutoff state and watchdog stay') {
    Map r = runRetry([at: 0L, attempts: 10], 1500.0G, true)
    assert r.state.shutoffPending != null
    assert !r.calls.any { it.toString().startsWith('unschedule') }
}
t('first slow resend sends off and logs one error') {
    Map r = runRetry([at: 0L, attempts: 19], 1500.0G, true)
    assert r.calls.count('off') == 1 && r.calls.count('error') == 1
}
t('between slow resends nothing is sent') {
    Map r = runRetry([at: 0L, attempts: 12], 1500.0G, true)
    assert !r.calls.contains('off') && r.state.shutoffPending.attempts == 13
}
t('a pump that reads off confirms') {
    Map r = runRetry([at: 0L, attempts: 40], 2.0G, true)
    assert r.calls == ['confirm'] && r.state.shutoffPending == null
}
t('a device without off is not called and logs an error') {
    Map r = runRetry([at: 0L, attempts: 1], 1500.0G, false)
    assert !r.calls.contains('off') && r.calls.contains('error')
}

// safeDownloadHubFile: a file not written yet reads as null (the endpoints then serve the header)
t('a missing file reads as null, not an error') {
    String script = 'import java.nio.file.AccessDeniedException\nimport java.nio.file.NoSuchFileException\n' +
        extract('private byte[] safeDownloadHubFile(') +
        "byte[] downloadHubFile(String n) { throw new NoSuchFileException(n) }\nvoid logWarn(String m) {}\nvoid logError(String m) {}\nvoid pauseExecution(long ms) {}\n" +
        "safeDownloadHubFile('pumpCycles.csv')"
    assert new GroovyShell().evaluate(script) == null
}

println "${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
