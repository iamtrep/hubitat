// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for CodeManager.groovy: registry writes under the reconcile gate go through atomicState, an
// unreadable type list does not unbind HPM components, a failed drift cache read does not wipe the stored results,
// job snapshots have one state key per kind, and the settings endpoint takes only real booleans. Platform calls are
// stubbed; no hub.
// Run: groovy apps/CodeManager/tests/test-state-races.groovy      (no hub; ~2 s)
import groovy.transform.Field
import java.nio.file.NoSuchFileException
@Field int pass = 0
@Field int fail = 0
@Field String src = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '../CodeManager.groovy').text

String body(String signature) {
    int start = src.indexOf(signature)
    assert start >= 0 : "not found: ${signature}"
    int open = src.indexOf('{', start); int depth = 0; int i = open
    for (; i < src.length(); i++) { char c = src.charAt(i); if (c == '{') depth++; else if (c == '}') { depth--; if (depth == 0) { i++; break } } }
    return src.substring(start, i)
}
String code = [
    'private Map importHpmLocked(Map h) {', 'static List parseHpmListSetting(Map setting) {', 'static String ckey(String kind, Object id) {',
    'Map compact(Map m) {', 'Map readDriftCache() {', 'private void persistDriftCache() {',
    'private void saveJobSnapshot(String kind, Map snap) {', 'private Map jobSlot(String kind) {',
    'Map apiUpdateSettings() {', 'Map jsonResponse(Map data) {',
].collect { body(it) }.join('\n')

String harness = '''
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.nio.file.NoSuchFileException
import java.util.concurrent.ConcurrentHashMap
class H {
    static final String DRIFT_FILE = "cm_drift.json"
    static final String HPM_IMPORT_FILE = "cm_hpm_import.json"
    Map state = [:]
    Map atomicState = [:]
    Map bulkParts = [:]
    List warnings = []
    Map files = [:]
    Object download                              // bytes, or a Throwable to throw
    ConcurrentHashMap DRIFT = new ConcurrentHashMap()
    boolean driftLoaded = false
    Map params = [:]
    Map saved = [:]
    def app = new Expando(updateSetting: { String k, Map v -> saved[k] = v.value })
    long now() { return 1000L }
    Object bulkPart(String k) { return bulkParts[k] }
    byte[] downloadHubFile(String n) { if (download instanceof Throwable) throw (Throwable) download; return (byte[]) download }
    void writeCmFile(String n, String t) { files[n] = t }
    void writePkgDoc(String k, Map p, Map m) {}
    Map render(Map m) { return m }
    void runIn(int s, String h) {}
    void refreshUpdateLabel() {}
    void logWarn(String s) { warnings << s }
    void logInfo(String s) {}
''' + code + '\n}\nreturn H'
Class H = new GroovyShell().parse(harness).run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

// One HPM package with one app and one driver, both installed.
Map hpm = [typeId: '1', instanceId: '2', _statusJson: [appSettings: [], appState: [[name: 'manifests', value: [
    'https://example.org/p.json': [packageName: 'P', version: '1.0', apps: [[heID: '10', namespace: 'n', name: 'A', id: 'm1']], drivers: [[heID: '20', namespace: 'n', name: 'D', id: 'm2']]]]]]]]

// --- the registry is read and written through atomicState under the reconcile gate (visible before the gate is released) ---
t('importHpmLocked reads and writes the registry through atomicState') {
    def h = H.newInstance(); h.bulkParts = [apps: [[id: '10']], drivers: [[id: '20']]]
    h.atomicState.pkgs = ['local:x': [o: 'local', c: [[k: 'app', id: '99']]]]
    Map r = h.importHpmLocked(hpm)
    assert r.components == 2 && r.dangling == 0
    assert h.atomicState.pkgs.keySet() == ['local:x', 'https://example.org/p.json'] as Set
    assert h.state.pkgs == null
}
t('no gated writer of the registry writes it through state') {
    ['Map reconcileRegistry(Map bulk) {', 'private Map importHpmLocked(Map h) {', 'private void flushFactsLocked() {', 'Map apiClearFacts() {'].each { String sig ->
        String b = body(sig)
        assert !(b =~ /(?<!atomic)state\.(pkgs|heldDocs)\s*=[^=]/) : sig
        assert !(b =~ /(?<!atomic)state\.(pkgs|heldDocs)\b/) : "reads state: ${sig}"
    }
}

// --- an unreadable type list is not an empty hub ---
t('a type list that could not be read skips the import and changes nothing') {
    ['apps', 'drivers'].each { String missing ->
        def h = H.newInstance(); h.bulkParts = [apps: [[id: '10']], drivers: [[id: '20']]]; h.bulkParts.remove(missing)
        Map before = ['https://example.org/p.json': [o: 'hpm', c: [[k: 'app', id: '10']]]]
        h.atomicState.pkgs = before
        assert h.importHpmLocked(hpm) == [unavailable: true] : missing
        assert h.atomicState.pkgs == before && h.state.hpm == null
    }
}
t('a real empty type list is imported, and its components are dangling') {
    def h = H.newInstance(); h.bulkParts = [apps: [], drivers: []]
    Map r = h.importHpmLocked(hpm)
    assert r.dangling == 2 && r.components == 0
}

// --- drift cache: only a missing file is empty ---
t('a failed read leaves the cache unloaded and the stored file untouched') {
    def h = H.newInstance(); h.download = new IOException('busy')
    h.readDriftCache()
    assert !h.driftLoaded && h.warnings
    h.DRIFT['app:1'] = [rhash: 'new']
    h.persistDriftCache()
    assert !h.files.containsKey('cm_drift.json')
}
t('an unparseable file leaves the cache unloaded') {
    def h = H.newInstance(); h.download = 'not json'.getBytes('UTF-8')
    h.readDriftCache()
    assert !h.driftLoaded
}
t('a missing file is an empty cache, and the next save writes') {
    [new NoSuchFileException('cm_drift.json'), null].each { Object d ->
        def h = H.newInstance(); h.download = d
        h.readDriftCache()
        assert h.driftLoaded
        h.DRIFT['app:1'] = [rhash: 'x']; h.persistDriftCache()
        assert h.files['cm_drift.json'].contains('app:1')
    }
}
t('after a failed read, a later read keeps the entries checked meanwhile and adds the stored ones') {
    def h = H.newInstance(); h.download = new IOException('busy')
    h.readDriftCache()
    h.DRIFT['app:1'] = [rhash: 'new']
    h.download = '{"app:1":{"rhash":"old"},"app:2":{"rhash":"kept","failCount":2}}'.getBytes('UTF-8')
    Map d = h.readDriftCache()
    assert h.driftLoaded && d['app:1'].rhash == 'new' && d['app:2'].failCount == 2
}

// --- one state key per job kind ---
t('job snapshots of different kinds are separate state keys') {
    def h = H.newInstance()
    h.saveJobSnapshot('facts', [id: 'facts-1'])
    h.saveJobSnapshot('drift', [id: 'drift-1'])
    assert h.state.keySet() == ['jobSlot_facts', 'jobSlot_drift'] as Set
    assert h.jobSlot('facts').id == 'facts-1' && h.jobSlot('drift').id == 'drift-1' && h.jobSlot('libraries') == null
}
t('initialize() moves the old shared map into per-kind keys') {
    String b = body('void initialize() {')
    assert b.contains("state.remove('jobSlots')") && b.contains('JOB_KINDS.each')
}

// --- settings endpoint ---
t('a string "false" is refused with 400 and nothing is saved') {
    def h = H.newInstance(); h.params = [data: '{"debugEnable":"false","txtEnable":true}']
    Map r = h.apiUpdateSettings()
    assert r.status == 400 && r.data.contains('debugEnable') && h.saved.isEmpty()
}
t('real booleans are saved') {
    def h = H.newInstance(); h.params = [data: '{"debugEnable":false,"txtEnable":true}']
    Map r = h.apiUpdateSettings()
    assert r.status == 200 && h.saved == [debugEnable: false, txtEnable: true]
}

println "${pass} passed, ${fail} failed"
if (fail) System.exit(1)
