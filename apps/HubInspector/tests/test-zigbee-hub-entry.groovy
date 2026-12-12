// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Mode 4 (extraction variant) unit test: the hub's own entry in zigbeeDetails.devices.
//
// Recent firmware lists the coordinator itself in /hub/zigbeeDetails/json devices[] as
// [name: "This hub", shortZigbeeId: "0000", messageCount: N] with no id. It is not a device:
// it must not count toward the Zigbee device count or the per-device message counts. Its count
// (frames the hub sends) ships separately as zigbeeHubSent.
//
// Run: groovy apps/HubInspector/tests/test-zigbee-hub-entry.groovy

File scriptFile = new File(getClass().protectionDomain.codeSource.location.toURI())
File groovySrc = new File(scriptFile.parentFile.parentFile, 'HubInspector.groovy')
assert groovySrc.exists() : "source not found: ${groovySrc}"
String src = groovySrc.text

String extract(String src, String signature) {
    int start = src.indexOf(signature)
    assert start >= 0 : "signature not found: ${signature}"
    int open = src.indexOf('{', start)
    int depth = 0
    for (int i = open; i < src.length(); i++) {
        if (src[i] == '{') depth++
        else if (src[i] == '}') { depth--; if (depth == 0) return src.substring(start, i + 1) }
    }
    throw new IllegalStateException("unbalanced braces for: ${signature}")
}

GroovyShell shell = new GroovyShell()
Script s = shell.parse(
    extract(src, 'List zigbeeDeviceEntries(Map zigbeeData) {') + '\n' +
    extract(src, 'List extractZigbeeMessageCounts(Map zigbeeData) {') + '\n' +
    extract(src, 'Integer zigbeeHubSentCount(Map zigbeeData) {') + '\n' +
    extract(src, 'List extractZwaveMessageCounts(Map zwaveData) {') + '\n' +
    extract(src, 'Map buildRadioStats(Map zwaveData, Map zigbeeData) {'))

Map fixture = [devices: [
    [name: 'This hub', shortZigbeeId: '0000', messageCount: 4349, active: true],
    [id: 50, name: 'Presence', shortZigbeeId: '0401', messageCount: 4320, active: true],
    [id: 51, name: 'Plug', shortZigbeeId: 'A1B2', messageCount: 12, active: true],
]]

List entries = s.zigbeeDeviceEntries(fixture)
assert entries*.id == [50, 51] : "hub entry kept: ${entries}"

List counts = s.extractZigbeeMessageCounts(fixture)
assert counts*.id == [50, 51] : "hub entry in message counts: ${counts}"
assert counts*.msgCount == [4320, 12]

// The hub's own count ships apart from the device counts.
assert s.zigbeeHubSentCount(fixture) == 4349
Map rs = s.buildRadioStats([:], fixture)
assert rs.zigbeeHubSent == 4349 && rs.zigbee*.id == [50, 51] && rs.zwave == []

// Older firmware: no hub entry; nothing dropped, no hub count.
assert s.zigbeeHubSentCount([devices: fixture.devices.drop(1)]) == null
assert s.zigbeeHubSentCount(null) == null
assert s.zigbeeDeviceEntries([devices: fixture.devices.drop(1)]).size() == 2
assert s.zigbeeDeviceEntries([:]) == []
assert s.extractZigbeeMessageCounts(null) == []

println 'PASS test-zigbee-hub-entry'
