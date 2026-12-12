// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Mode 4 (extraction variant) unit test for the hub page's "messages sent by the hub" line.
// Brace-extracts hubSentCount and hubSentText from the shipped ZigbeeWorkbench.groovy; no hub.
//
// Run: groovy apps/ZigbeeWorkbench/tests/test-hub-sent.groovy

File scriptFile = new File(getClass().protectionDomain.codeSource.location.toURI())
File groovySrc = new File(scriptFile.parentFile.parentFile, 'ZigbeeWorkbench.groovy')
assert groovySrc.exists() : "source not found: ${groovySrc}"
String src = groovySrc.text

String extract(String src, String signature) {
    int start = src.indexOf(signature)
    assert start >= 0 : "signature not found: ${signature}"
    int depth = 0
    for (int i = src.indexOf('{', start); i < src.length(); i++) {
        if (src[i] == '{') depth++
        else if (src[i] == '}') { depth--; if (depth == 0) return src.substring(start, i + 1) }
    }
    throw new IllegalStateException("unbalanced braces for: ${signature}")
}

def app = new GroovyShell().evaluate(
    extract(src, 'static Integer hubSentCount(Map details) {') + '\n' +
    extract(src, 'static String hubSentText(Integer count, Long uptimeSeconds) {') + '\nthis')

// Shape of /hub/zigbeeDetails/json on 2.5.3.148 and later: the hub's own entry has no id.
Map details = [devices: [
    [id: 50, name: 'Plug', shortZigbeeId: '0401', messageCount: 4320],
    [name: 'This hub', shortZigbeeId: '0000', messageCount: 4349, active: true],
]]
assert app.hubSentCount(details) == 4349
assert app.hubSentCount([devices: [details.devices[0]]]) == null   // firmware without the entry
assert app.hubSentCount([:]) == null
assert app.hubSentCount(null) == null

assert app.hubSentText(null, 600L) == null
assert app.hubSentText(4349, null) == '4349'
assert app.hubSentText(4349, 0L) == '4349'
assert app.hubSentText(600, 3600L) == '600 (10.00 a minute since the hub started)'
assert app.hubSentText(1, 180L) == '1 (0.33 a minute since the hub started)'

println 'PASS test-hub-sent'
