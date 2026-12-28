// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
// Extraction test: loads startRecovery(), recoveryWatchdog(), checkLowLoad(), scheduleLoadCheck() and the static
// guards from the shipped SwitchMonitor source and runs them against stubbed state and devices. Covers one recovery
// chain per group, a stuck chain expiring, the watchdog, per-switch and per-load grace, and one pending low-load
// check per group. Also the status table's Load column and pausing a switch.
// Run: groovy apps/tests/test-switch-monitor-guards.groovy      (no hub)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field String text = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '../SwitchMonitor.groovy').text
String grab(String head) {
    int from = text.indexOf(head)
    if (from < 0) return ''    // a helper the shipped source lacks: the tests that call it fail
    int to = text.indexOf('\n}\n', from)
    return text.substring(from, to + 3)
}
String body = ['static boolean graceElapsed', 'static Long nextLoadCheckAt', 'static boolean isOrphanLoadCheck',
               'void startRecovery(Map data)', 'void checkLowLoad(Map data)', 'private void scheduleLoadCheck',
               'private List getActionableSwitches', 'static boolean recoveryStale', 'private long recoveryLongestWaitMs',
               'void recoveryWatchdog()', 'private String getStatusText()', 'private static String formatDuration', 'private static String durationSince', 'private String tipTime',
               'private boolean isPaused', 'private List getPausedSwitches', 'private String getPausedNote', 'private void pauseSwitches',
               'private void schedulePauseEnd', 'void endExpiredPauses()', 'private List<String> dropExpiredPauses',
               'private void resumeSwitch', 'void switchDeviatedHandler(evt)', 'void switchRestoredHandler(evt)', 'void powerHandler(evt)',
               'private void evaluateGroupLoad', 'private boolean evaluateGroupSwitches', 'private static String escapeHtml'].collect { grab(it) }.join('\n')
body = body.replace('DeviceWrapper', 'Object')    // the stub devices are maps; only the type name changes
String stubs = '''
    static final Integer DEFAULT_LOAD_GRACE_MINUTES = 2
    static final Integer DEFAULT_LOAD_REMINDER_MINUTES = 30
    static final Integer DEFAULT_VERIFY_DELAY_SECONDS = 10
    static final Integer DEFAULT_RETRY_INTERVAL_SECONDS = 30
    Map state = [:]
    Map settings = [:]
    long clock = 1_000_000_000L
    List calls = []
    List notes = []
    long now() { clock }
    void checkVersion() {}
    void logInfo(String m) {}
    void logDebug(String m) {}
    void logTrace(String m) {}
    void logWarn(String m) {}
    void logError(String m) {}
    String getGroupTargetState(int g) { "on" }
    String getGroupLabel(int g) { "G" }
    List devices = []
    List getGroupDevices(int g) { devices }
    int graceSecs = 300
    int getGroupGracePeriodSeconds(int g) { graceSecs }
    String getGroupGracePeriodLabel(int g) { "5 minute(s)" }
    boolean getBoolGroupSetting(int g, String n, boolean d = false) { n == "enableLoadMonitoring" ? true : d }
    BigDecimal getDecimalGroupSetting(int g, String n, def d) { 50.0 }
    int getIntGroupSetting(int g, String n, int d) { n == "loadGraceMinutes" ? 2 : (n == "loadReminderMinutes" ? 30 : d) }
    void sendGroupNotification(int g, String m) { notes << m }
    void attemptRecovery(Map d) { calls << "attempt" }
    void logSched(String m) {}
    void unschedule(String h) { calls << "unschedule:${h}" }
    Map location = [timeZone: TimeZone.getTimeZone("UTC")]
    List getAllMonitoredSwitches() { devices }
    List<Integer> findGroupsForDevice(String id, String t) { t == "on" ? [1] : [] }
    List<Integer> findLoadMonitoringGroupsForDevice(String id) { [1] }
    List runOpts = []
    void runIn(int secs, String h, Map o) { calls << "runIn:${h}:${secs}"; runOpts << o }
    Map getGroupState(int g) { state.groupState = state.groupState ?: [:]; state.groupState["" + g] = state.groupState["" + g] ?: [recoveryActive: false, retryCount: 0, lowLoadDevices: [:]]; state.groupState["" + g] }
    void saveGroupState(int g, Map gs) { state.groupState["" + g] = gs }
    Map sw(String name, String value, Long sinceMs) { [displayName: name, id: name, currentSwitch: value, hasCapability: { String c -> true }, getLastActivity: { -> new Date(clock) }, currentValue: { String a -> 10.0 }, currentState: { String a -> sinceMs == null ? null : [date: new Date(sinceMs)] }] }
'''
Class C = new GroovyShell().parse("import groovy.transform.Field\nclass C {\n${stubs}\n${body}\n}\nreturn C").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

t('graceElapsed: due only after the full grace') {
    assert !C.graceElapsed(1000L, 1000L + 60_000L, 300_000L)
    assert C.graceElapsed(1000L, 1000L + 300_000L, 300_000L)
    assert C.graceElapsed(null, 5L, 300_000L)
}
t('startRecovery: a second job does nothing while a chain runs') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "off", a.clock - 400_000L)]
    a.getGroupState(1).recoveryActive = true
    a.getGroupState(1).recoveryStepAt = a.clock - 20_000L
    a.startRecovery([groupNum: 1])
    assert a.calls == [] && a.notes == []
}
t('startRecovery: a chain whose step is overdue past its longest wait plus 5 min no longer blocks') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "off", a.clock - 4_000_000L)]
    a.getGroupState(1).recoveryActive = true
    a.getGroupState(1).recoveryStepAt = a.clock - 331_000L    // 30 s retry interval + 300 s, plus 1 s
    a.startRecovery([groupNum: 1])
    assert a.calls == ["attempt"]
    assert a.getGroupState(1).recoveryStepAt == a.clock
}
t('recoveryStale: bounds') {
    assert C.recoveryStale(null, 1_000_000L, 30_000L)
    assert !C.recoveryStale(1_000_000L - 330_000L, 1_000_000L, 30_000L)
    assert C.recoveryStale(1_000_000L - 330_001L, 1_000_000L, 30_000L)
}
t('recoveryWatchdog: a switch past grace with no chain gets one') {
    def a = C.newInstance()
    a.state.groups = [1]
    a.devices = [a.sw("A", "off", a.clock - 400_000L)]
    a.recoveryWatchdog()
    assert a.calls == ["attempt"] && a.getGroupState(1).recoveryActive
}
t('recoveryWatchdog: leaves a live chain, a group that gave up, a switch within grace, and an outage alone') {
    def a = C.newInstance()
    a.state.groups = [1]
    a.devices = [a.sw("A", "off", a.clock - 400_000L)]
    a.getGroupState(1).recoveryActive = true
    a.getGroupState(1).recoveryStepAt = a.clock - 20_000L
    a.recoveryWatchdog()
    a.getGroupState(1).recoveryActive = false
    a.getGroupState(1).gaveUp = true
    a.recoveryWatchdog()
    a.getGroupState(1).gaveUp = false
    a.devices = [a.sw("A", "off", a.clock - 60_000L)]
    a.recoveryWatchdog()
    a.devices = [a.sw("A", "off", a.clock - 400_000L)]
    a.state.powerOutage = true
    a.recoveryWatchdog()
    assert a.calls == [] && a.notes == []
}
t('evaluateGroupSwitches: a manual check does not start a second chain, notify again or reset the count') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "off", a.clock - 400_000L)]
    a.getGroupState(1).recoveryActive = true
    a.getGroupState(1).recoveryStepAt = a.clock - 20_000L
    a.getGroupState(1).retryCount = 3
    a.evaluateGroupSwitches(1, a.devices, "on", "Manual check")
    assert a.calls == [] && a.notes == [] && a.getGroupState(1).retryCount == 3
}
t('evaluateGroupSwitches: a stuck chain or none starts a new one') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "off", a.clock - 400_000L)]
    a.evaluateGroupSwitches(1, a.devices, "on", "Startup check")
    assert a.calls == ["attempt"] && a.notes.size() == 1
    def b = C.newInstance()
    b.devices = [b.sw("A", "off", b.clock - 4_000_000L)]
    b.getGroupState(1).recoveryActive = true
    b.getGroupState(1).recoveryStepAt = b.clock - 400_000L
    b.evaluateGroupSwitches(1, b.devices, "on", "Startup check")
    assert b.calls == ["attempt"]
}
t('scheduleLoadCheck: the job runs late rather than being lost (misfire ignore)') {
    def a = C.newInstance()
    a.scheduleLoadCheck(1, 120_000L)
    assert a.runOpts[0].misfire == "ignore"
}
t('escapeHtml: & < > quotes') {
    assert C.escapeHtml('<b>"A" & \'B\'</b>') == '&lt;b&gt;&quot;A&quot; &amp; &#39;B&#39;&lt;/b&gt;'
    assert C.escapeHtml(null) == ''
}
t('startRecovery: starts a chain when none runs') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "off", a.clock - 400_000L)]
    a.startRecovery([groupNum: 1])
    assert a.calls == ["attempt"] && a.getGroupState(1).recoveryActive
}
t('startRecovery: a switch off for 1 min of a 5 min grace does not start recovery (restored and deviated again)') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "off", a.clock - 60_000L)]
    a.startRecovery([groupNum: 1])
    assert a.calls == [] && a.notes == []
}
t('startRecovery: a not-yet-due switch is not named when another is due') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "off", a.clock - 400_000L), a.sw("B", "off", a.clock - 20_000L)]
    a.startRecovery([groupNum: 1])
    assert a.calls == ["attempt"]
    assert a.notes.every { it.startsWith("A turned") } : a.notes.toString()
}
t('checkLowLoad: a load low for 20 s of a 2 min grace is not reported') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "on", null), a.sw("B", "on", null)]
    a.getGroupState(1).lowLoadDevices = [A: a.clock - 130_000L, B: a.clock - 20_000L]
    a.checkLowLoad([groupNum: 1])
    assert a.notes.size() == 1 && a.notes[0].contains("A (") && !a.notes[0].contains("B (") : a.notes.toString()
}
t('checkLowLoad: the not-yet-due load gets a check at its own due time, not a 30 min reminder only') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "on", null), a.sw("B", "on", null)]
    a.getGroupState(1).lowLoadDevices = [A: a.clock - 130_000L, B: a.clock - 20_000L]
    a.checkLowLoad([groupNum: 1])
    assert a.calls == ["runIn:checkLowLoad:100"] : a.calls.toString()
}
t('checkLowLoad: only not-yet-due loads schedule one check and send nothing') {
    def a = C.newInstance()
    a.devices = [a.sw("B", "on", null)]
    a.getGroupState(1).lowLoadDevices = [B: a.clock - 20_000L]
    a.checkLowLoad([groupNum: 1])
    assert a.notes == [] && a.calls == ["runIn:checkLowLoad:100"] : a.calls.toString()
}
t('scheduleLoadCheck: two drops and a manual check leave one pending job') {
    def a = C.newInstance()
    a.scheduleLoadCheck(1, 120_000L)
    a.clock += 10_000L
    a.scheduleLoadCheck(1, 120_000L)
    a.scheduleLoadCheck(1, 120_000L)
    assert a.calls.size() == 1 : a.calls.toString()
}
t('scheduleLoadCheck: a sooner need adds a job; a later one does not') {
    def a = C.newInstance()
    a.scheduleLoadCheck(1, 1_800_000L)
    a.scheduleLoadCheck(1, 120_000L)
    a.scheduleLoadCheck(1, 1_800_000L)
    assert a.calls == ["runIn:checkLowLoad:1800", "runIn:checkLowLoad:120"] : a.calls.toString()
}
t('checkLowLoad: the reminder is not duplicated when two jobs fired') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "on", null)]
    a.getGroupState(1).lowLoadDevices = [A: a.clock - 130_000L]
    a.checkLowLoad([groupNum: 1])
    a.checkLowLoad([groupNum: 1])   // second job of the same drop: the reminder is already live
    assert a.calls.count { it.startsWith("runIn") } == 1 : a.calls.toString()
    assert a.notes.size() == 1 : a.notes.toString()
}
t('checkLowLoad: a leftover job that fires before the live one does nothing') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "on", null)]
    a.getGroupState(1).lowLoadDevices = [A: a.clock - 130_000L]
    a.getGroupState(1).loadCheckDueAt = a.clock + 600_000L
    a.checkLowLoad([groupNum: 1])
    assert a.notes == [] && a.calls == []
}
t('getStatusText: Load column tells no metering, no value yet and a reading apart') {
    def a = C.newInstance()
    a.state.groups = [1]
    def dev = { String name, boolean meter, power -> [displayName: name, id: name, currentSwitch: "on",
        hasCapability: { String c -> meter }, getLastActivity: { -> null }, currentValue: { String n -> power }, currentState: { String n -> null }] }
    a.devices = [dev("Plain", false, null), dev("Silent", true, null), dev("Metered", true, 60.0), dev("Zero", true, 0)]
    String html = a.getStatusText()
    Map cells = html.split("<tr").findAll { it.contains("/device/edit/") }.collectEntries { String row ->
        List tds = (row =~ /<td[^>]*>(.*?)<\/td>/).collect { it[1] }
        [(tds[0].replaceAll("<[^>]+>", "")): tds[2].replaceAll("<[^>]+>", "")]
    }
    assert cells == [Plain: "n/a", Silent: "no report", Metered: "60.0W", Zero: "0W"] : cells.toString()
}
t('getStatusText: durations sit in the State and Load cells, a paused switch shows its end, no Since column') {
    def a = C.newInstance()
    a.state.groups = [1]
    a.devices = [a.sw("Off", "off", a.clock - 725_000L), a.sw("Low", "on", null), a.sw("Held", "off", a.clock - 725_000L)]
    a.getGroupState(1).lowLoadDevices = [Low: a.clock - 370_000L]
    a.pauseSwitches(["Held"], 1)
    String html = a.getStatusText()
    String shown = html.replaceAll("<[^>]+>", "|").replaceAll("[|]+", "|")
    assert !shown.contains("Since")
    assert shown.contains("|OFF| for 12m 5s|") && shown.contains("|10.0W|, low for 6m 10s|") : shown
    assert shown.contains("|off (paused until Jan 12 14:46)|") : shown
}

t('getStatusText: a switch that never reported its state shows no report') {
    def a = C.newInstance()
    a.state.groups = [1]
    a.devices = [a.sw("New", null, null)]
    assert a.getStatusText().contains("no report</td>")
}

def paused = { List devs ->
    def a = C.newInstance()
    a.state.groups = [1]
    a.devices = devs.collect { a.sw(it[0], it[1], a.clock - 400_000L) }
    a.pauseSwitches(["A"], 1)
    a
}
t('pause: only the paused switch is left alone; one job ends it') {
    def a = paused([["A", "off"], ["B", "off"]])
    assert a.calls == ["runIn:endExpiredPauses:3600"] : a.calls.toString()
    assert a.getActionableSwitches(a.devices, "on")*.id == ["B"]
}
t('pause: a paused switch that turns off schedules nothing and a low load is not tracked') {
    def a = paused([["A", "on"]])
    a.calls.clear()
    a.switchDeviatedHandler([device: [id: "A"], displayName: "A", value: "off"])
    a.powerHandler([device: [id: "A", currentSwitch: "on"], displayName: "A", numberValue: 1.0])
    a.evaluateGroupLoad(1)
    assert a.calls == [] && a.getGroupState(1).lowLoadDevices == [:]
}
t('pause: pausing clears a low load already tracked') {
    def a = C.newInstance()
    a.devices = [a.sw("A", "on", null)]
    a.getGroupState(1).lowLoadDevices = [A: 1L]
    a.pauseSwitches(["A"], 4)
    assert a.getGroupState(1).lowLoadDevices == [:]
}
t('pause: at its end a switch still off is turned back on with a notice that says so') {
    def a = paused([["A", "off"]])
    a.clock += 3_600_000L
    a.calls.clear()
    a.endExpiredPauses()
    assert a.calls == ["attempt", "unschedule:endExpiredPauses"] : a.calls.toString()
    assert a.notes.size() == 1 && a.notes[0].startsWith("Pause ended: A turned off") : a.notes.toString()
}
t('pause: a switch turned off just before the end still gets its grace period') {
    def a = paused([["A", "off"]])
    a.clock += 3_600_000L
    a.devices = [a.sw("A", "off", a.clock - 60_000L)]
    a.calls.clear()
    a.endExpiredPauses()
    assert a.calls == ["runIn:startRecovery:240", "unschedule:endExpiredPauses"] : a.calls.toString()
}
t('pause: turning the switch back on ends it') {
    def a = paused([["A", "on"]])
    a.switchRestoredHandler([device: [id: "A"], displayName: "A", value: "on"])
    assert a.state.pausedSwitches == [:] && !a.isPaused("A")
}
t('pause: the watchdog ends an expired pause whose job was lost, and starts one chain') {
    def a = paused([["A", "off"]])
    a.clock += 5_000_000L
    a.calls.clear()
    a.recoveryWatchdog()
    assert a.calls.count { it == "attempt" } == 1 : a.calls.toString()
}
t('pause: two pauses, the job moves on to the later one') {
    def a = paused([["A", "on"], ["B", "on"]])
    a.pauseSwitches(["B"], 4)
    a.clock += 3_600_000L
    a.calls.clear()
    a.endExpiredPauses()
    assert a.isPaused("B") && !a.isPaused("A")
    assert a.calls*.toString().contains("runIn:endExpiredPauses:10800") : a.calls.toString()
}

println "${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
