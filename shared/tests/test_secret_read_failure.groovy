// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit tests for what apps and drivers do when a stored secret can't be decrypted: they erase nothing
// and send no request without it. The shipped functions are extracted by name and run on stubs.
//   groovy shared/tests/test_secret_read_failure.groovy

import java.util.concurrent.ConcurrentHashMap

root = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile.parentFile.parentFile
passed = 0; failed = 0
void check(String name, Object got, Object want) {
    if (got == want) { passed++; println "[PASS] ${name}" }
    else { failed++; println "[FAIL] ${name}: expected ${want}, got ${got}" }
}
String extract(String path, String signature) {
    String text = new File(root, path).text
    int start = text.indexOf("\n" + signature)
    assert start >= 0 : "not found in ${path}: ${signature}"
    int depth = 0
    for (int i = text.indexOf("{\n", start); i < text.length(); i++) {
        if (text[i] == "{") depth++
        else if (text[i] == "}" && --depth == 0) return text.substring(start, i + 1).replaceFirst(/private /, "")
    }
    throw new IllegalStateException("unbalanced braces: ${signature}")
}
// Anything not defined here is recorded in calls and returns null
Script load(String code, Map vars) {
    Binding b = new Binding([calls: [], settings: [:], state: [:], secret: null] + vars)
    Script s = new GroovyShell(b).parse('''
        String readSecret(String n, String setting = null) { secret }
        boolean hasSecret(String n, String setting = null) { true }
        boolean secretsEncrypted() { settings.encryptSecrets != false }
        def methodMissing(String n, args) { calls << n; null }
    ''' + code)
    return s
}

// ── Blink: an empty refresh token would be refused, and a refusal clears both tokens ──
Script s = load(extract('integrations/Blink/BlinkManager.groovy', 'boolean refreshAccessToken() {')
    .replace('groovyx.net.http.HttpResponseException', 'IOException'), [:])
check("Blink: refresh fails", s.refreshAccessToken(), false)
check("Blink: no request, no tokens cleared", s.binding.calls.findAll { it in ['httpPost', 'clearTokensOnly'] }, [])

// ── VisiblAir: no login with an empty password ──
String login = extract('integrations/visiblair/VisiblAirManager.groovy', 'private void loginThen(')
Map va = [API_TOKEN: [:], app: [id: 7], VISIBLAIR_API: 'u', HTTP_TIMEOUT: 1, apiEmail: 'a@b.c',
          JsonOutput: groovy.json.JsonOutput]
s = load(login, va)
s.loginThen('poll', 'x')
check("VisiblAir: no login sent", s.binding.calls.contains('asynchttpPost'), false)
check("VisiblAir: logged, sensors offline", s.binding.calls, ['logError', 'setAllChildrenHealth'])
s = load(login, va + [secret: 'pw'])
s.loginThen('poll', 'x')
check("VisiblAir: a readable password logs in", s.binding.calls.contains('asynchttpPost'), true)

// ── Android TV: the pairing stays, and comes back with the key ──
String key = extract('drivers/androidtv/AndroidTVRemote.groovy', 'private String clientKey() {')
List events = []
Map st = [cert: 'c', tvCert: 't', paired: true, keyEnc: 'x']
Map dev = [currentValue: { String a -> events ? events[-1] : 'paired' }]
s = load('void sendEvent(Map e) { events << e.value }\n' + key, [state: st, events: events, device: dev])
check("Android TV: no key", s.clientKey(), null)
check("Android TV: certificates and pairing kept", [st.cert, st.tvCert, st.paired], ['c', 't', true])
check("Android TV: shown as unpaired", events, ['unpaired'])
s.binding.secret = 'k'
check("Android TV: key readable again", s.clientKey(), 'k')
check("Android TV: shown as paired again", events, ['unpaired', 'paired'])
s.clientKey()
check("Android TV: said once", events.size(), 2)

// ── IP Reachability: a Save leaves the stored values and their masks alone ──
String store = extract('drivers/IPReachabilitySensor.groovy', 'private void storeHttpUrl() {')
Closure ip = { Map split, Map stt ->
    Script x = load('Map splitSecrets(String u, Map kept) { split }\nMap urlSecrets() { [:] }\n' + store,
        [state: stt, split: split, SAVED_URL: new ConcurrentHashMap(), settings: [httpURL: 'masked'],
         device: [id: 9, updateSetting: { String n, Map v -> stt.wrote = v.value }, removeSetting: { String n -> }]])
    x.storeHttpUrl()
    return x
}
Map unread = [httpUrlSecretsEnc: 'x']
s = ip([missing: ['token'], secrets: [:], masked: 'bare'], unread)
check("IP Reachability: unreadable values not rewritten", s.binding.calls.contains('writeSecret'), false)
check("IP Reachability: masks kept in the preference", [unread.wrote, s.binding.SAVED_URL['9']], [null, 'masked'])
s = ip([missing: [], secrets: [token: 'new'], masked: 'm2'], [httpUrlSecretsEnc: 'x'])
check("IP Reachability: a newly typed value is stored", s.binding.calls.contains('writeSecret'), true)

// ── Log Monitor: turning encryption off keeps a URL it can't read ──
String mig = extract('apps/LogMonitor/LogMonitor.groovy', 'private void migrateFilters() {')
Map f = [id: 1, httpUrlEnc: 'x', httpUrlShown: 'shown']
load(mig, [state: [filters: [f]], settings: [encryptSecrets: false]]).migrateFilters()
check("Log Monitor: unreadable URL stays encrypted", [f.httpUrlEnc, f.httpUrl], ['x', null])
f = [id: 1, httpUrlEnc: 'x', httpUrlShown: 'shown']
load('String filterHttpUrl(Map m) { "http://h" }\n' + mig, [state: [filters: [f]], settings: [encryptSecrets: false]]).migrateFilters()
check("Log Monitor: a readable one goes back to plain", [f.httpUrlEnc, f.httpUrl], [null, 'http://h'])

println "\n${passed} passed, ${failed} failed"
if (failed) System.exit(1)
