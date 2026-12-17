// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit test for the LAN signal in enrichDevices (the fullJson classification pass).
//
// Children of LAN integrations such as Kasa, Google TV or IPP Printer have the hub's network flag
// (fullJson device.network) and a null controllerType. The pass must read the flag as LAN, cache
// it, and re-read a cache entry written before the flag was cached.
//
// BRACE-EXTRACTS enrichDevices, classifyFromParentApp and isBuiltinLocalApp from the shipped
// HubInspector.groovy; the hub read, the cache, logging and name helpers are stubbed.
//
// Run: groovy apps/HubInspector/tests/test-enrich-network-flag.groovy

File scriptFile = new File(getClass().protectionDomain.codeSource.location.toURI())
File groovySrc = new File(System.getenv('HI_SRC') ?: new File(scriptFile.parentFile.parentFile, 'HubInspector.groovy').path)
String src = groovySrc.text

String extract(String src, String signature) {
    int start = src.indexOf(signature)
    assert start >= 0 : "signature not found: ${signature}"
    int open = src.indexOf('{', start)
    int depth = 0
    Character quote = null   // braces inside '...' or "..." literals don't count
    for (int i = open; i < src.length(); i++) {
        char c = src.charAt(i)
        if (quote != null) {
            if (c == (char) '\\') i++
            else if (c == quote) quote = null
            continue
        }
        if (c == (char) '/' && i + 1 < src.length() && src.charAt(i + 1) == (char) '/') { i = src.indexOf('\n', i); continue }
        if (c == (char) '"' || c == (char) '\'') quote = c
        else if (c == (char) '{') depth++
        else if (c == (char) '}') { depth--; if (depth == 0) return src.substring(start, i + 1) }
    }
    throw new IllegalStateException("unbalanced braces for: ${signature}")
}
String field(String src, String name) {
    java.util.regex.Matcher m = (src =~ /(?ms)^@Field static final [^=]+ ${name} = (\[.*?^\]|.*?$)/)
    assert m.find() : "${name} not found"
    return m.group(0).replace('@Field static final ', '@Field ')
}

String localApps = src.contains('BUILTIN_LOCAL_APP_TYPES') ?
    field(src, 'BUILTIN_LOCAL_APP_TYPES') + '\n' + extract(src, 'private boolean isBuiltinLocalApp(String appType, Boolean builtin) {').replace('private ', '') : ''
String code = '''import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap
@Field String CONN_LAN_DIRECT = "lan_direct"
@Field String CONN_CLOUD = "cloud"
@Field String CONN_VIRTUAL = "virtual"
@Field String CONN_OTHER = "other"
@Field Map state = [:]
@Field ConcurrentHashMap CACHE = new ConcurrentHashMap()
@Field Map FULL = [:]
@Field int reads = 0
ConcurrentHashMap controllerTypeCache() { CACHE }
Map hubMapRequest(String path, String what, int t) { reads++; [ok: true, data: FULL[path.tokenize('/')[-1]]] }
String fullJsonControllerType(Map fj) { fj?.device?.controllerType }
String safeToString(v, String d = "") { v == null ? d : v.toString() }
void logNet(String s) {}
Map lookupIntegration(String s) { null }
String cleanIntegrationName(String s) { s }
''' + field(src, 'VALID_CONN') + '\n' + field(src, 'FULL_JSON_PATH_PREFIX') + '\n' + field(src, 'CONTROLLER_TYPE_CONN') + '\n' +
    localApps + '\n' +
    extract(src, 'private Map classifyFromParentApp(String appType, String appLabel, boolean isLan, Boolean builtin) {').replace('private ', '') + '\n' +
    extract(src, 'Map enrichDevices(Map uncertainDevices, Set communityAppTypeNames = [] as Set) {') +
    '\nreturn this'
def h = new GroovyShell().evaluate(code)

int pass = 0, fail = 0
def t = { String name, Closure c ->
    try { c(); pass++; println "  ok   ${name}" }
    catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" }
}

println 'enrich network flag'

Map kasa = [parentApp: [appType: [name: 'Kasa Integration', user: false]], device: [controllerType: null, network: true]]

t('network flag with a null controllerType is lan_direct') {
    h.CACHE.clear(); h.FULL = ['10': kasa]
    assert h.enrichDevices(['10': null])['10'].connectionType == 'lan_direct'
}

t('the flag is cached and used without a second read') {
    h.CACHE.clear(); h.FULL = ['10': kasa]; h.reads = 0
    h.enrichDevices(['10': null])
    assert h.CACHE['10'].net == 'true'
    assert h.enrichDevices(['10': null])['10'].connectionType == 'lan_direct'
    assert h.reads == 1
}

t('a cache entry without the flag is read again') {
    h.CACHE.clear(); h.FULL = ['10': kasa]; h.reads = 0
    h.CACHE['10'] = [parentAppTypeName: 'Kasa Integration', controllerType: '', ctSrc: 'device', connHint: '', builtin: 'true']
    assert h.enrichDevices(['10': null])['10'].connectionType == 'lan_direct'
    assert h.reads == 1
}

t('no flag and no controllerType keeps the parent-app rule') {
    h.CACHE.clear(); h.FULL = ['11': [parentApp: [appType: [name: 'Blink Manager', user: true]], device: [network: false]]]
    assert h.enrichDevices(['11': null])['11'].connectionType != 'lan_direct'
}

println "\n${pass} passed, ${fail} failed"
if (fail) System.exit(1)
