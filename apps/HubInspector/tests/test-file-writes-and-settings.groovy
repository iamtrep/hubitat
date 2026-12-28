// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
//
// Extraction test: loads the shipped functions from HubInspector.groovy and runs them with the hub
// calls stubbed. No hub needed.
//  - A File Manager write or delete that fails is reported as a failure: the checkpoint index cache
//    keeps the old list, a delete leaves the entry, the clear-all routes answer false.
//  - A scheduled snapshot records its time only once saved, so a failed one runs again next day.
//  - The settings API clamps numbers to the page's ranges.
//  - hubStampToMs places both passes of the hour repeated when daylight time ends.
//  - Two audit starts at once: the second is refused while the first holds the claim.
//  - The async checkpoint reads stage and cache each value.
// Run: groovy apps/HubInspector/tests/test-file-writes-and-settings.groovy

import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0

@Field String src = new File(new File(new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile.parentFile, 'HubInspector.groovy').path).text

// A top-level function ends at the first closing brace in column 0.
String extract(String sig) {
    int start = src.indexOf(sig)
    assert start >= 0 : "signature not found: ${sig}"
    int end = src.indexOf('\n}\n', start)
    return src.substring(start, end + 2)
}
// A @Field declaration runs to the first blank line.
String extractField(String sig) {
    int start = src.indexOf(sig)
    assert start >= 0 : "field not found: ${sig}"
    return src.substring(start, src.indexOf('\n\n', start))
}
void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

String harness = """
import java.util.concurrent.ConcurrentHashMap
import groovy.transform.Field
@Field static List cachedCheckpointIndex = null
@Field static volatile Map asyncCheckpointStaging = null
@Field static final ConcurrentHashMap<String, Map> TTL_CACHE = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, ConcurrentHashMap> AUDIT_SCANS = new ConcurrentHashMap<>()
@Field static final long AUDIT_STALE_MS = 600_000
@Field static final String CHECKPOINT_INDEX_FILE = 'idx.json'
@Field static final String PERFORMANCE_COMPARISON_FILE = 'cmp.json'
@Field static final String CHECKPOINT_DETAIL_PREFIX = 'cp_'
@Field static final String SNAPSHOTS_FILE = 'snaps.json'
@Field static final long SNAPSHOT_STATS_MAX_AGE_MS = 1L
@Field Map settings = [:]
@Field Map state = [:]
@Field Map location = [timeZone: TimeZone.getTimeZone('America/Toronto')]
@Field long nowMs = Date.parse('yyyy-MM-dd HH:mm', '2026-12-28 12:00', TimeZone.getTimeZone('America/Toronto')).time
long now() { nowMs }
${extractField('@Field static final ConcurrentHashMap<String, Long> AUDIT_START_CLAIM')}
${extractField('@Field static final Map CHECKPOINT_INTERVALS')}   // and SETTING_RANGES
@Field Map params = [:]
@Field Map saved = [:]
@Field Map app = [updateSetting: { String k, Map v -> saved[k] = v.value }]
${extract('Map apiUpdateSettings() {')}
${extract('static Number clampSetting(String key, Number v) {')}
${extract('private void cachePut(String key, Object data) {')}
${extract('boolean saveCheckpointIndex(List index) {')}
${extract('String saveCheckpointDetail(Map cp) {')}
${extract('boolean persistCheckpoint(Map cp, List memHistory = null) {')}
${extract('static int findEntryIndexByKey(List entries, Object key) {')}
${extract('String deleteCheckpoint(Object key) {')}
${extract('boolean deleteCheckpointDetail(String filename) {')}
${extract('boolean clearAllCheckpoints() {')}
${extract('String deleteSnapshot(Object key) {')}
${extract('boolean clearAllSnapshots() {')}
${extract('boolean saveSnapshots(List snapshots) {')}
${extract('boolean deleteFile(String fileName) {')}
${extract('Long hubStampToMs(String stamp, Map hourCache) {')}
${extract('void createScheduledSnapshot() {')}
${extract('Map apiAuditStart() {')}
${extract('void asyncOnCheckpointRead(resp, data) {')}
this
"""
def app = new GroovyShell().evaluate(harness)

boolean writeOk = true
boolean deleteOk = true
List deleted = []
app.metaClass.writeFile = { String f, String d -> writeOk }
app.metaClass.deleteHubFile = { String f -> if (!deleteOk) throw new IOException('disk'); deleted << f }
['logInfo', 'logWarn', 'logError', 'logDebug', 'logNet'].each { String n -> app.metaClass."${n}" = { String m -> } }
app.metaClass.detailFilenameFor = { Object ms -> "cp_${ms}.json" }
app.metaClass.buildIntervalSummary = { long ms, List h -> [:] }
app.metaClass.buildCheckpointIndexEntry = { Map cp, String f -> [timestampMs: cp.timestampMs, detailFile: f] }
List storedIdx = [[timestampMs: 1L, detailFile: 'cp_1.json']]
app.metaClass.loadCheckpointIndexChecked = { -> new ArrayList(storedIdx) }
List storedSnaps = [[timestampMs: 5L], [timestampMs: 6L]]
app.metaClass.loadSnapshotsChecked = { -> new ArrayList(storedSnaps) }
app.metaClass.listHubFiles = { String p -> [[name: 'cp_1.json']] }

// ---- writes that fail
t('a failed index write leaves the cached index as it was') {
    app.cachedCheckpointIndex = [[timestampMs: 1L]]
    writeOk = false
    assert app.saveCheckpointIndex([]) == false
    assert app.cachedCheckpointIndex == [[timestampMs: 1L]]
}
t('a landed index write updates the cache') {
    writeOk = true
    assert app.saveCheckpointIndex([[timestampMs: 2L]])
    assert app.cachedCheckpointIndex == [[timestampMs: 2L]]
}
t('a failed detail write is not indexed') {
    writeOk = false
    assert app.saveCheckpointDetail([timestampMs: 9L]) == null
    assert app.persistCheckpoint([timestampMs: 9L]) == false
}
t('persistCheckpoint reports a landed write') {
    writeOk = true
    assert app.persistCheckpoint([timestampMs: 9L], [])
}
t('a trim whose index write fails keeps the dropped detail files') {
    app.settings.maxCheckpoints = 1; deleted.clear()
    app.metaClass.writeFile = { String f, String d -> f != 'idx.json' }
    assert app.persistCheckpoint([timestampMs: 9L], []) == false
    assert deleted.isEmpty()
    app.metaClass.writeFile = { String f, String d -> writeOk }
    app.settings.remove('maxCheckpoints')
}
t('a trim deletes the dropped detail files once the index is written') {
    app.settings.maxCheckpoints = 1; deleted.clear(); writeOk = true
    assert app.persistCheckpoint([timestampMs: 9L], [])
    assert deleted == ['cp_1.json']
    app.settings.remove('maxCheckpoints')
}
t('a checkpoint delete whose index write fails is an error and keeps the detail file') {
    writeOk = false; deleted.clear()
    assert app.deleteCheckpoint(1L)
    assert deleted.isEmpty()
}
t('a checkpoint delete that lands removes the detail file') {
    writeOk = true; deleted.clear()
    assert app.deleteCheckpoint(1L) == null
    assert deleted == ['cp_1.json']
}
t('a snapshot delete whose write fails is an error') {
    writeOk = false
    assert app.deleteSnapshot(5L)
    writeOk = true
    assert app.deleteSnapshot(5L) == null
}
t('clear-all answers false when a delete fails, and drops the cached index only when it is gone') {
    deleteOk = false
    app.cachedCheckpointIndex = [[timestampMs: 1L]]
    assert app.clearAllSnapshots() == false
    assert app.clearAllCheckpoints() == false
    assert app.cachedCheckpointIndex == null
    deleteOk = true
    assert app.clearAllSnapshots()
    assert app.clearAllCheckpoints()
    assert app.cachedCheckpointIndex == []
}

// ---- scheduled snapshot retry
t('a failed scheduled snapshot records no time') {
    app.state.clear()
    app.metaClass.createSnapshot = { long ms -> false }
    app.createScheduledSnapshot()
    assert app.state.lastScheduledSnapshotMs == null
    app.metaClass.createSnapshot = { long ms -> true }
    app.createScheduledSnapshot()
    assert app.state.lastScheduledSnapshotMs == app.nowMs
}

// ---- settings ranges
t('numbers are clamped to the page ranges') {
    assert app.clampSetting('maxCheckpoints', -5) == 1
    assert app.clampSetting('maxCheckpoints', 500) == 50
    assert app.clampSetting('maxCheckpoints', 12) == 12
    assert app.clampSetting('warnCpuLoad', 0.0G) == 0.1G
    assert app.clampSetting('critTempC', 150.5G) == 100
    assert app.clampSetting('unknownKey', 7) == 7
}

t('the settings API refuses an unknown interval and clamps numbers') {
    app.metaClass.checkVersion = { -> }
    app.metaClass.jsonResponse = { Map m -> m }
    int reinit = 0
    app.metaClass.unsubscribe = { -> }
    app.metaClass.unschedule = { -> }
    app.metaClass.initialize = { -> reinit++ }
    app.params = [data: '{"checkpointInterval": "abc", "maxCheckpoints": -5}']
    assert app.apiUpdateSettings().success
    assert !app.saved.containsKey('checkpointInterval')
    assert app.saved.maxCheckpoints == 1
    assert reinit == 0
    app.params = [data: '{"checkpointInterval": "15"}']
    app.apiUpdateSettings()
    assert app.saved.checkpointInterval == '15' && reinit == 1
}

// ---- autumn hour
t('both passes of the repeated hour get their own instant') {
    Map cache = [:]
    List stamps = ['11-01 00:55:00', '11-01 01:00:00', '11-01 01:55:00', '11-01 01:00:00', '11-01 01:55:00', '11-01 02:00:00']
    List ms = stamps.collect { app.hubStampToMs(it, cache) }
    List steps = (1..<ms.size()).collect { (ms[it] - ms[it - 1]).intdiv(60_000L) }
    assert steps == [5, 55, 5, 55, 5] : "minutes between rows: ${steps}"
    assert new Date(ms[1]).toInstant().toString() == '2026-11-01T05:00:00Z'
}
t('an ordinary hour is unchanged') {
    long ms = app.hubStampToMs('12-28 10:30:15', [:])
    assert new Date(ms).toInstant().toString() == '2026-12-28T15:30:15Z'
}

// ---- audit start claim
t('a second audit start while the first holds the claim is refused') {
    app.metaClass.checkVersion = { -> }
    app.metaClass.jsonResponse = { Map m -> m }
    int built = 0
    app.metaClass.startAuditClaimed = { -> built++; [scanId: 'x'] }
    app.AUDIT_START_CLAIM.put('at', app.nowMs)
    assert app.apiAuditStart().error
    assert built == 0
    app.AUDIT_START_CLAIM.clear()
    assert app.apiAuditStart().scanId == 'x'
    assert app.AUDIT_START_CLAIM.isEmpty() : 'the claim is released'
    app.AUDIT_START_CLAIM.put('at', app.nowMs - 120_000L)
    assert app.apiAuditStart().scanId == 'x' : 'a lost claim expires'
}

// ---- async checkpoint reads
t('each async checkpoint read is staged and cached') {
    int next = -1
    app.metaClass.chainNextCheckpointRead = { int i -> next = i }
    app.metaClass.asyncText = { r, String n -> r.body }
    app.metaClass.parseSystemResources = { String s -> [csv: s] }
    app.metaClass.parseMemoryHistory = { String s -> [[csv: s]] }
    app.asyncCheckpointStaging = [:]
    app.asyncOnCheckpointRead([body: '41.5'], [i: 1])
    assert app.asyncCheckpointStaging.temperature == 41.5f && next == 2
    assert app.TTL_CACHE.temperature.data == 41.5f
    app.asyncOnCheckpointRead([body: 'Date,Free\n1,2'.bytes.encodeBase64().toString()], [i: 0])
    assert app.asyncCheckpointStaging.resources == [csv: 'Date,Free\n1,2'] : 'a base64 CSV body is decoded'
    app.asyncOnCheckpointRead([body: null], [i: 2])
    assert app.asyncCheckpointStaging.databaseSize == null && next == 3
    app.asyncOnCheckpointRead([body: 'a,b'], [i: 3])
    assert app.asyncCheckpointStaging.memHistory == [[csv: 'a,b']]
}

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
