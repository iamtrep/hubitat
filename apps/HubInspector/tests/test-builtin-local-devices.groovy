// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit test for the connection type of devices that built-in apps create without a flag.
//
// Group devices (Groups and Scenes), Motion Zone sensors and Hub Variables connectors have no
// radio, isVirtual or isNetwork flag and a built-in parent app, so the parent-app rule used to
// label them cloud. They are local software devices: virtual, with no integration, as the hub
// already flags Room Lights and scene activators. A community app of the same name keeps the
// parent-app rule, which gives other (cloud is never derived), and Ecobee stays cloud through
// its INTEGRATION_OVERRIDES entry.
//
// BRACE-EXTRACTS classifyFromParentApp and isBuiltinLocalApp from the shipped
// HubInspector.groovy with INTEGRATION_OVERRIDES; lookupIntegration (same substring match, no
// File Manager file) and cleanIntegrationName (identity) are stubbed.
//
// Run: groovy apps/HubInspector/tests/test-builtin-local-devices.groovy

File scriptFile = new File(getClass().protectionDomain.codeSource.location.toURI())
File groovySrc = new File(scriptFile.parentFile.parentFile, 'HubInspector.groovy')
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

java.util.regex.Matcher fm = (src =~ /(?ms)^@Field static final Set<String> BUILTIN_LOCAL_APP_TYPES = \[.*?\]/)
assert fm.find() : "BUILTIN_LOCAL_APP_TYPES not found"
java.util.regex.Matcher om = (src =~ /(?ms)^@Field static final Map INTEGRATION_OVERRIDES = \[.*?^\]/)
assert om.find() : "INTEGRATION_OVERRIDES not found"
String code = '''import groovy.transform.Field
@Field String CONN_LAN_DIRECT = "lan_direct"
@Field String CONN_CLOUD = "cloud"
@Field String CONN_VIRTUAL = "virtual"
@Field String CONN_OTHER = "other"
Map lookupIntegration(String s) {
    if (!s) return null
    String lower = s.toLowerCase()
    return INTEGRATION_OVERRIDES.find { k, v -> lower.contains(k) }?.value
}
String cleanIntegrationName(String s) { s }
''' + om.group(0).replace('@Field static final ', '@Field ') + '\n' + fm.group(0).replace('@Field static final ', '@Field ') + '\n' +
    extract(src, 'private boolean isBuiltinLocalApp(String appType, Boolean builtin) {').replace('private ', '') + '\n' +
    extract(src, 'private Map classifyFromParentApp(String appType, String appLabel, boolean isLan, Boolean builtin) {').replace('private ', '') +
    '\nreturn this'
def h = new GroovyShell().evaluate(code)

int pass = 0, fail = 0
def t = { String name, Closure c ->
    try { c(); pass++; println "  ok   ${name}" }
    catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" }
}

println 'built-in local devices'

['Group-2.1', 'Group-3.0', 'Motion Zone', 'Hub Variables'].each { String type ->
    t("${type} child with no flag is virtual, no integration") {
        assert h.classifyFromParentApp(type, null, false, true) ==
            [connectionType: 'virtual', integration: null, builtin: true]
    }
}

t('a community app named like a built-in keeps the parent-app rule') {
    assert h.classifyFromParentApp('Motion Zone', null, false, false).connectionType == 'other'
}

t('unknown builtin flag keeps the parent-app rule') {
    assert h.classifyFromParentApp('Group-2.1', null, false, null).connectionType == 'other'
}

t('Ecobee Integration stays cloud, from its override entry') {
    assert h.classifyFromParentApp('Ecobee Integration', null, false, true).connectionType == 'cloud'
}

t('a built-in integration with a LAN signal stays lan_direct') {
    assert h.classifyFromParentApp('Kasa Integration', null, true, true).connectionType == 'lan_direct'
}

t('a name that only contains a listed one does not match') {
    assert h.classifyFromParentApp('HVAC Interlock Group', null, false, true).connectionType == 'other'
}

t('a parent-app device with no LAN signal and no entry is other, not cloud') {
    assert h.classifyFromParentApp('YoLink Device Service', null, false, false) ==
        [connectionType: 'other', integration: 'YoLink Device Service', builtin: false]
}

println "\n${pass} passed, ${fail} failed"
if (fail) System.exit(1)
