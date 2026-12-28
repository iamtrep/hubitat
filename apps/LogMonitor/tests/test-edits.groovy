// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for LogMonitor.groovy's filter and bridge edit saves: editLinkIndex (which item an
// edit link opens), savePendingFilter and savePendingBridge (an edit saves to the item it opened, found by
// its id or DNI, and never to the item that took its place after a delete in another tab). The shipped
// functions run in a small host class; settings, state, child devices and the work queue are stubs.
// Run: groovy apps/LogMonitor/tests/test-edits.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field String src = new File(new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '..'), 'LogMonitor.groovy').text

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
import java.util.concurrent.ConcurrentHashMap
class H {
${fieldLine('SLOW_PATTERNS')}
    Map app = [id: 7]
    Map state = [:]
    Map settings = [:]
    List<Map> queued = []
    List<String> devices = []
    void removeSetting(String k) { settings.remove(k) }
    Map buildFilterFromSettings(Object id) { [label: settings.fLabel, includePattern: settings.fIncludePattern ?: '', excludePattern: ''] }
    String slowPatternError(String text) { null }
    boolean secretsEncrypted() { false }
    String maskUrl(String u) { u }
    void pushWanted() {}
    boolean queueWork(Map item) { queued << item; true }
    void clearFilterSettings() { settings.clear() }
    void clearBridgeSettings() { settings.remove('bLabel'); settings.remove('bHubAddress') }
    Map getChildDevice(String dni) { dni in devices ? [setLabel: { String l -> }, updateSetting: { a, b -> }, reconnect: {}] : null }
    void addChildDevice(String ns, String type, String dni, Map props) { devices << dni }
${fn('static String notifyKey(')}
${fn('static int editLinkIndex(')}
${fn('private int nextFilterId(')}
${fn('private String filterKey(')}
${fn('private static String httpUrlKey(')}
${fn('private static Set<String> httpUrlKeys(')}
${fn('static String patternError(')}
${fn('private void savePendingFilter(')}
${fn('private void endFilterEdit(')}
${fn('private void savePendingBridge(')}
}
return H
""".replace('app.removeSetting(', 'removeSetting(').replace('ChildDeviceWrapper dev', 'def dev')
def H = new GroovyShell().parse(host).run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

List<Map> filters() { [[id: 1, label: 'one'], [id: 2, label: 'two'], [id: 3, label: 'three']] }

// --- editLinkIndex
t('an edit link opens the item named by its key, wherever it now sits') {
    assert H.editLinkIndex(filters(), 'id', 2, null) == 1
    assert H.editLinkIndex(filters(), 'id', '3', null) == 2
    assert H.editLinkIndex(filters(), 'id', 9, null) == -1
}
t('an add link (-1) opens a new form even when a key is passed too') {
    assert H.editLinkIndex(filters(), 'id', 2, -1) == -1
    assert H.editLinkIndex(filters(), 'id', null, null) == -1
}

// --- savePendingFilter
t('a filter edit saves to the filter it opened after an earlier filter was deleted') {
    def h = H.newInstance()
    h.state.filters = filters()
    h.state.editingFilterIndex = 1          // opened "two" while it was second
    h.state.editingFilterId = 2
    h.state.filters.remove(0)               // "one" deleted in another tab: "two" is first now
    h.settings.fLabel = 'two edited'
    h.savePendingFilter()
    assert h.state.filters.collect { it.label } == ['two edited', 'three']
    assert h.state.filters.collect { it.id } == [2, 3]
}
t('a filter deleted while its page was open is not saved over another filter, and the page says so') {
    def h = H.newInstance()
    h.state.filters = filters()
    h.state.editingFilterIndex = 1
    h.state.editingFilterId = 2
    h.state.filters.remove(1)               // "two" itself deleted in another tab
    h.settings.fLabel = 'two edited'
    h.savePendingFilter()
    assert h.state.filters.collect { it.label } == ['one', 'three']
    assert h.state.filterError?.contains('not saved')
    assert h.state.editingFilterIndex == null && h.state.editingFilterId == null
}
t('a new filter is added') {
    def h = H.newInstance()
    h.state.filters = filters()
    h.state.editingFilterIndex = -1
    h.state.editingFilterId = 4
    h.settings.fLabel = 'four'
    h.savePendingFilter()
    assert h.state.filters.collect { it.id } == [1, 2, 3, 4]
}

// --- savePendingBridge
List<Map> bridges() { [[label: 'a', dni: 'logmon-bridge-0'], [label: 'b', dni: 'logmon-bridge-1'], [label: 'c', dni: 'logmon-bridge-2']] }

t('a bridge edit saves to the bridge it opened after an earlier bridge was deleted') {
    def h = H.newInstance()
    h.state.bridges = bridges()
    h.state.editingBridgeIndex = 1
    h.state.editingBridgeDni = 'logmon-bridge-1'
    h.state.bridges.remove(0)
    h.settings.bLabel = 'b edited'
    h.savePendingBridge()
    assert h.state.bridges.collect { it.label } == ['b edited', 'c']
    assert h.devices.isEmpty()
}
t('a bridge deleted while its page was open is neither saved over another nor added again') {
    def h = H.newInstance()
    h.state.bridges = bridges()
    h.state.editingBridgeIndex = 2
    h.state.editingBridgeDni = 'logmon-bridge-2'
    h.state.bridges.remove(2)
    h.settings.bLabel = 'c edited'
    h.savePendingBridge()
    assert h.state.bridges.collect { it.label } == ['a', 'b']
    assert h.devices.isEmpty()
    assert h.state.filterError?.contains('not saved')
    assert h.state.editingBridgeIndex == null && h.state.editingBridgeDni == null
}
t('a new bridge is added with a fresh DNI') {
    def h = H.newInstance()
    h.state.bridges = bridges()
    h.state.editingBridgeIndex = -1
    h.settings.bLabel = 'd'
    h.savePendingBridge()
    assert h.state.bridges.size() == 4 && h.state.bridges[3].dni == 'logmon-bridge-3' && h.devices == ['logmon-bridge-3']
}

println "\n${pass} passed, ${fail} failed"
if (fail) System.exit(1)
