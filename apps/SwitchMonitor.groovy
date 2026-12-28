// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 Switch Monitor

 Monitors switches that must remain on (or off) at all times. Switches are
 organized into groups, each with its own target state, devices, timing,
 notification, and load monitoring configuration.

 If any monitored switch deviates from its group's target state and stays
 that way for a configurable grace period, the app automatically corrects it.
 It retries in a loop until the switch responds or the maximum number of
 attempts is reached, and optionally notifies the user.

 For must-stay-on groups with power metering, the app can also monitor the
 connected load and notify the user if power drops below a per-device minimum
 watt threshold (e.g., a freezer compressor failing).

 == Flow (per group) ==

 Event-driven (normal operation):
 1. A monitored switch deviates from its target state
 2. Wait the grace period (configurable per group)
 3. If still wrong: notify and send corrective command
 4. Wait verification delay, then check:
    - If correct: recovery complete
    - If still wrong: notify, wait retry interval, go back to step 3
 5. Give up after max retries (or loop forever if set to 0)

 == Load monitoring (must-stay-on groups only) ==

 1. A power event arrives below the per-device minimum watt threshold
 2. Wait the load grace period
 3. If still below threshold and switch is on: notify user
 4. Re-notify at the configured reminder interval until power recovers

 == Pausing a switch ==

 A paused switch is not corrected and raises no low-load alert; the rest of its group stays
 protected. The pause ends at its set time, from the Resume button, or when the switch returns to its
 target state. A switch still in the wrong state when the pause ends is corrected as usual.

 == State-based (startup / preferences saved) ==

 1. Refresh all switches that support it (startup only)
 2. For each group, find switches in the wrong state
 3. If wrong longer than the grace period: recover immediately
 4. If wrong for less than the grace period: schedule a delayed check

 == Power outage awareness (optional, global) ==

 - A switch (ON = outage) or PowerSource device (not mains = outage) signals an outage
 - Active recovery is cancelled during the outage for must-stay-on groups
 - Load monitoring alerts are cleared during outage
 - When power is restored: refresh all monitored switches, then re-evaluate
 */
import com.hubitat.app.DeviceWrapper
import groovy.transform.CompileStatic
import groovy.transform.Field

@Field static final String APP_NAME = "Switch Monitor"
@Field static final String CODE_VERSION = "3.0.9"

@Field static final Integer DEFAULT_GRACE_MINUTES = 5
@Field static final Integer DEFAULT_GRACE_SECONDS = 0
@Field static final Integer DEFAULT_RETRY_INTERVAL_SECONDS = 30
@Field static final Integer DEFAULT_VERIFY_DELAY_SECONDS = 10
@Field static final Integer DEFAULT_MAX_RETRIES = 10
@Field static final Integer DEFAULT_LOAD_GRACE_MINUTES = 2
@Field static final Integer DEFAULT_LOAD_REMINDER_MINUTES = 30
@Field static final Integer STARTUP_REFRESH_DELAY_SECONDS = 5
@Field static final Integer POST_OUTAGE_REFRESH_DELAY_SECONDS = 5

definition(
    name: APP_NAME,
    namespace: "iamtrep",
    author: "pj",
    description: "Monitors switches that must remain on or off, organized in groups with independent timing, notifications, and load monitoring.",
    menu: "Automations", // new in platform 2.5.0
    category: "Convenience",
    singleInstance: false,
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/SwitchMonitor.groovy",
    iconUrl: "",
    iconX2Url: "",
    iconX3Url: ""
)

preferences {
    page(name: "mainPage")
    page(name: "groupPage")
    page(name: "removeGroupPage")
    page(name: "groupDeletedPage")
    page(name: "checkNowPage")
}

// ── Pages ────────────────────────────────────────────────────────────────────

Map mainPage() {
    dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
        section("Current Status") {
            paragraph getStatusText()
            List wrongDevices = getWrongStateDevices()
            if (wrongDevices) {
                wrongDevices.each { Map entry ->
                    String cmd = entry.targetState == "on" ? "Turn on" : "Turn off"
                    input "btnFix_${entry.deviceId}_${entry.targetState}", "button",
                        title: "${cmd} ${entry.displayName}"
                }
            }
            getPausedSwitches().each { dev ->
                input "btnResume_${dev.id}", "button", title: "Resume monitoring ${dev.displayName}"
            }
            href "checkNowPage", title: "Check all devices now", description: "Run a full evaluation of all switches and load levels"
        }

        List pausable = getAllMonitoredSwitches().findAll { !isPaused(it.id.toString()) }
        if (pausable) {
            section("Pause", hideable: true, hidden: !settings.pauseDevices) {
                paragraph "Stop correcting a switch for a while, for example to cut a monitored plug on purpose. The pause also ends when the switch returns to its target state. A switch still in the wrong state when the pause ends is turned back."
                input "pauseDevices", "enum", title: "Switches to pause", multiple: true, required: false, submitOnChange: true,
                    options: pausable.collectEntries { [(it.id.toString()): it.displayName] }
                input "pauseHours", "enum", title: "Pause for", options: ["1": "1 hour", "4": "4 hours", "24": "24 hours"],
                    defaultValue: "1", required: false, submitOnChange: true
                if (settings.pauseDevices) input "btnPause", "button", title: "Pause"
            }
        }

        section("Device Groups") {
            List<Integer> groups = (List<Integer>)(state.groups ?: [])
            if (groups.isEmpty()) {
                paragraph "No groups configured. Add a group to start monitoring switches."
            } else {
                groups.eachWithIndex { Integer groupNum, int idx ->
                    String groupLabel = getGroupLabel(groupNum)
                    String targetState = getGroupTargetState(groupNum).toUpperCase()
                    List devices = getGroupDevices(groupNum)
                    int devCount = devices?.size() ?: 0
                    String summary = "Must stay ${targetState}, ${devCount} device(s)"
                    if (getBoolGroupSetting(groupNum, "enableLoadMonitoring")) {
                        BigDecimal minLoad = getDecimalGroupSetting(groupNum, "minLoadWatts", 0)
                        if (minLoad > 0) summary += ", min load ${minLoad}W"
                    }
                    href "groupPage", title: groupLabel, description: summary,
                        params: [groupNum: groupNum]
                }
            }
            input "btnNewGroup", "button", title: "Add new group"
        }

        section("Power Outage", hideable: true, hidden: true) {
            paragraph "Optionally pause recovery during a power outage. Choose a switch (ON = outage) or a device with the PowerSource capability (outage when not on mains). When power is restored, all monitored switches are refreshed and re-evaluated."
            input "outageIndicatorSwitch", "capability.switch", title: "Outage indicator switch (ON = outage)", required: false
            input "outageIndicatorPower", "capability.powerSource", title: "Power source device (outage when not on mains)", required: false
        }

        section("Logging", hideable: true, hidden: true) {
            input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
            input "enableDebug", "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (settings.enableDebug) {
                input "enableTrace", "bool", title: "Enable trace logging (verbose)", defaultValue: false
            }
        }

        section("App Label") {
            label title: "Name this instance", required: false
        }
    }
}

Map groupPage(params) {
    Integer groupNum
    if (params?.groupNum) {
        state.currGroupNum = params.groupNum as Integer
        groupNum = params.groupNum as Integer
    } else {
        groupNum = state.currGroupNum as Integer
    }
    String g = "group${groupNum}"
    String groupLabel = getGroupLabel(groupNum)

    dynamicPage(name: "groupPage", title: groupLabel, nextPage: "mainPage") {
        section("Target State") {
            input "${g}.targetState", "enum", title: "Switches must stay", options: ["on": "ON", "off": "OFF"],
                defaultValue: "on", required: true, submitOnChange: true
        }

        section("Devices") {
            input "${g}.devices", "capability.switch", title: "Switches to monitor", multiple: true, required: false, submitOnChange: true
        }

        section("Group Label") {
            input "${g}.label", "text", title: "Name this group", required: false
        }

        section("Notifications") {
            input "${g}.notifyDevices", "capability.notification", title: "Notification devices", multiple: true, required: false
            input "${g}.notifyPrefix", "text", title: "Notification prefix (e.g. for Pushover title)", required: false
            input "${g}.notifyOnRecovery", "bool", title: "Notify when correcting a switch", defaultValue: true
            input "${g}.notifyOnFailure", "bool", title: "Notify when a switch fails to recover", defaultValue: true
            input "${g}.notifyOnLowLoad", "bool", title: "Notify when load drops below minimum", defaultValue: true
        }

        String targetState = (String)(settings["${g}.targetState"] ?: "on")
        List devices = settings["${g}.devices"]

        if (targetState == "on" && devices) {
            section("Load Monitoring", hideable: true, hidden: true) {
                paragraph "Monitor connected load on switches that report power. If load drops below the minimum, you will be notified. Use separate groups for devices that need different thresholds."
                input "${g}.enableLoadMonitoring", "bool", title: "Enable load monitoring", defaultValue: false, submitOnChange: true
                if (settings["${g}.enableLoadMonitoring"]) {
                    List powerDevices = devices.findAll { it.hasCapability("PowerMeter") }
                    if (powerDevices) {
                        input "${g}.minLoadWatts", "decimal", title: "Minimum load (watts)",
                            defaultValue: 0, required: true, range: "0..10000"
                        input "${g}.loadGraceMinutes", "number", title: "Minutes to wait before alerting on low load",
                            defaultValue: DEFAULT_LOAD_GRACE_MINUTES, required: true, range: "1..60"
                        input "${g}.loadReminderMinutes", "number", title: "Minutes between repeat notifications",
                            defaultValue: DEFAULT_LOAD_REMINDER_MINUTES, required: true, range: "5..1440"
                    } else {
                        paragraph "None of the selected devices support power reporting."
                    }
                }
            }
        }

        section("Timing", hideable: true, hidden: true) {
            input "${g}.graceMinutes", "number", title: "Minutes to wait before taking action",
                defaultValue: DEFAULT_GRACE_MINUTES, required: true, range: "0..60"
            input "${g}.graceSeconds", "number", title: "Additional seconds to wait",
                defaultValue: DEFAULT_GRACE_SECONDS, required: true, range: "0..59"
            input "${g}.retryInterval", "number", title: "Seconds between retries",
                defaultValue: DEFAULT_RETRY_INTERVAL_SECONDS, required: true, range: "5..300"
            input "${g}.verifyDelay", "number", title: "Seconds to wait before verifying switch state",
                defaultValue: DEFAULT_VERIFY_DELAY_SECONDS, required: true, range: "1..60"
            input "${g}.maxRetries", "number", title: "Maximum retry attempts (0 = unlimited)",
                defaultValue: DEFAULT_MAX_RETRIES, required: true, range: "0..100"
        }

        section("") {
            href "removeGroupPage", title: "Delete this group", description: "Remove this group and all its settings",
                params: [groupNum: groupNum]
        }
    }
}

Map removeGroupPage(params) {
    Integer groupNum
    if (params?.groupNum) {
        state.currGroupNum = params.groupNum as Integer
        groupNum = params.groupNum as Integer
    } else {
        groupNum = state.currGroupNum as Integer
    }
    String groupLabel = getGroupLabel(groupNum)

    dynamicPage(name: "removeGroupPage", title: "Delete ${groupLabel}?", nextPage: "mainPage") {
        section {
            paragraph "Are you sure you want to delete <b>${escapeHtml(groupLabel)}</b> and all its settings?"
            href "groupDeletedPage", title: "Yes, delete this group", params: [groupNum: groupNum]
            href "groupPage", title: "Cancel — go back", params: [groupNum: groupNum]
        }
    }
}

// The group is named by number, so a re-render of this page finds nothing left to delete.
Map groupDeletedPage(params) {
    Integer groupNum = params?.groupNum != null ? params.groupNum as Integer : null
    List<Integer> groups = (List<Integer>)(state.groups ?: [])
    String label = null
    if (groupNum != null && groups.contains(groupNum)) {
        label = getGroupLabel(groupNum)
        removeSettingsForGroup(groupNum)
        groups.removeAll { it == groupNum }   // remove(Integer) would remove by index
        state.groups = groups
        Map allGroupState = (Map)(state.groupState ?: [:])
        allGroupState.remove(groupNum.toString())
        state.groupState = allGroupState
    }
    state.remove("currGroupNum")

    dynamicPage(name: "groupDeletedPage", title: "Group Deleted", install: false, uninstall: false, nextPage: "mainPage") {
        section {
            paragraph label ? "<b>${escapeHtml(label)}</b> has been deleted." : "This group was already deleted."
        }
    }
}

void appButtonHandler(String btn) {
    checkVersion()
    if (btn == "btnNewGroup") {
        List<Integer> groups = (List<Integer>)(state.groups ?: [])
        Integer newNum = groups ? (groups.max() + 1) : 1
        groups << newNum
        state.groups = groups
    } else if (btn == "btnPause") {
        pauseSwitches([settings.pauseDevices].flatten().findAll { it }.collect { it.toString() }, (settings.pauseHours ?: "1") as int)
        app.removeSetting("pauseDevices")
    } else if (btn.startsWith("btnResume_")) {
        resumeSwitch(btn - "btnResume_", "resumed from the app page")
        schedulePauseEnd()
    } else if (btn.startsWith("btnFix_")) {
        List parts = (btn - "btnFix_").split("_") as List
        String deviceId = parts[0]
        String targetState = parts[1]
        DeviceWrapper dev = (DeviceWrapper) getAllMonitoredSwitches().find { it.id.toString() == deviceId }
        if (dev) {
            logCmd "Manual command: turning ${targetState} ${dev.displayName}"
            targetState == "on" ? dev.on() : dev.off()
        }
    }
}

Map checkNowPage() {
    List allSwitches = getAllMonitoredSwitches()
    List refreshable = allSwitches.findAll { it.hasCommand("refresh") }
    if (refreshable) {
        refreshable.each { it.refresh() }
    }

    evaluateGroups("Manual check")

    dynamicPage(name: "checkNowPage", title: "Check All Devices", install: false, uninstall: false) {
        section {
            paragraph getStatusText()
            paragraph "<i>Refreshed ${refreshable.size()} device(s) and triggered evaluation. Tap Done to return.</i>"
        }
    }
}

// ── Lifecycle ────────────────────────────────────────────────────────────────

void installed() {
    initialize()
}

void updated() {
    unsubscribe()
    unschedule()
    initialize()
    if (settings.enableDebug || settings.enableTrace) runIn(1800, "logsOff")
}

void uninstalled() {
    unschedule()
}

void initialize() {
    checkVersion(false)
    migrateFromV2IfNeeded()

    List<Integer> groups = (List<Integer>)(state.groups ?: [])
    state.powerOutage = isOutageActive()

    // Initialize per-group state and subscriptions
    Map allGroupState = (Map)(state.groupState ?: [:])
    groups.each { Integer groupNum ->
        String key = groupNum.toString()
        if (!allGroupState.containsKey(key)) {
            allGroupState[key] = [recoveryActive: false, retryCount: 0, lowLoadDevices: [:]]
        } else {
            Map gs = (Map) allGroupState[key]
            gs.recoveryActive = false
            gs.gaveUp = false
            gs.retryCount = 0
            gs.loadCheckDueAt = null    // unschedule() in updated() dropped the pending check
            // Prune low-load devices no longer monitored
            String targetState = getGroupTargetState(groupNum)
            if (targetState == "on" && getBoolGroupSetting(groupNum, "enableLoadMonitoring")
                    && getDecimalGroupSetting(groupNum, "minLoadWatts", 0) > 0) {
                List devices = getGroupDevices(groupNum)
                Set activeIds = (devices ?: []).findAll { it.hasCapability("PowerMeter") }
                    .collect { it.id.toString() } as Set
                Map lowLoad = (Map)(gs.lowLoadDevices ?: [:])
                lowLoad.keySet().retainAll(activeIds)
                gs.lowLoadDevices = lowLoad
            } else {
                gs.lowLoadDevices = [:]
            }
            allGroupState[key] = gs
        }

        List devices = getGroupDevices(groupNum)
        if (!devices) return
        String targetState = getGroupTargetState(groupNum)

        if (targetState == "on") {
            subscribe(devices, "switch.off", "switchDeviatedHandler")
            subscribe(devices, "switch.on", "switchRestoredHandler")
        } else {
            subscribe(devices, "switch.on", "switchDeviatedHandler")
            subscribe(devices, "switch.off", "switchRestoredHandler")
        }

        // Load monitoring subscriptions
        if (targetState == "on" && getBoolGroupSetting(groupNum, "enableLoadMonitoring")
                && getDecimalGroupSetting(groupNum, "minLoadWatts", 0) > 0) {
            devices.findAll { it.hasCapability("PowerMeter") }.each { dev ->
                subscribe(dev, "power", "powerHandler")
            }
        }
    }
    state.groupState = allGroupState

    Set monitoredIds = getAllMonitoredSwitches().collect { it.id.toString() } as Set
    state.pausedSwitches = ((Map)(state.pausedSwitches ?: [:])).findAll { monitoredIds.contains(it.key) }
    dropExpiredPauses()     // evaluateGroups below picks these switches up
    schedulePauseEnd()

    subscribe(location, "systemStart", "systemStartHandler")
    // Watchdog for the recovery chain (ARCHITECTURE.md, Shared hub resources, rule 6); random offset.
    Random rng = new Random()
    schedule("${rng.nextInt(60)} ${rng.nextInt(30)}/30 * ? * *", "recoveryWatchdog")

    if (outageIndicatorSwitch) {
        subscribe(outageIndicatorSwitch, "switch", "outageIndicatorSwitchHandler")
    }
    if (outageIndicatorPower) {
        subscribe(outageIndicatorPower, "powerSource", "outageIndicatorPowerHandler")
    }

    // Evaluate current load for all groups
    if (!state.powerOutage) {
        groups.each { Integer groupNum ->
            if (getGroupTargetState(groupNum) == "on" && getBoolGroupSetting(groupNum, "enableLoadMonitoring")) {
                evaluateGroupLoad(groupNum)
            }
        }
    }

    int totalDevices = groups.sum { Integer gn -> getGroupDevices(gn)?.size() ?: 0 } ?: 0
    logDebug "Initialized — ${groups.size()} group(s), ${totalDevices} device(s)${state.powerOutage ? ' (power outage active)' : ''}"
    evaluateGroups("Preferences saved")
}

void checkVersion(boolean reinit = true) {
    if (state.version == CODE_VERSION) return
    if (!reinit) {
        logVer "New version: ${CODE_VERSION} (was: ${state.version})"
        state.version = CODE_VERSION
        state.remove("reinitArmedAt")
        return
    }
    if (now() - ((state.reinitArmedAt ?: 0L) as long) < 60000L) return
    state.reinitArmedAt = now()
    runIn(1, "updated", [misfire: "ignore"])
}

// ── Event Handlers ───────────────────────────────────────────────────────────

void systemStartHandler(evt) {
    checkVersion()
    logInfo "Hub startup detected — refreshing monitored switches"
    List allSwitches = getAllMonitoredSwitches()
    List refreshable = allSwitches.findAll { it.hasCommand("refresh") }
    if (refreshable) {
        logTrace "Refreshing ${refreshable.size()} switch(es): ${refreshable.collect { it.displayName }.join(', ')}"
        refreshable.each { it.refresh() }
    }
    runIn(STARTUP_REFRESH_DELAY_SECONDS, "startupCheck")
}

void startupCheck() {
    checkVersion()
    dropExpiredPauses()
    schedulePauseEnd()
    evaluateGroups("Startup check")
}

void switchDeviatedHandler(evt) {
    checkVersion()
    logTrace "switchDeviatedHandler fired: ${evt.displayName} (${evt.device.id}) -> ${evt.value}"
    String devId = evt.device.id.toString()
    if (isPaused(devId)) {
        logInfo "${evt.displayName} turned ${evt.value} while paused — not correcting it"
        return
    }
    // Determine which target state this event deviates FROM
    String deviatedTarget = (evt.value == "off") ? "on" : "off"
    List<Integer> groups = findGroupsForDevice(devId, deviatedTarget)
    logTrace "Found ${groups.size()} matching group(s) for device ${devId} with target ${deviatedTarget}"

    groups.each { Integer groupNum ->
        String groupLabel = getGroupLabel(groupNum)
        String targetState = getGroupTargetState(groupNum)
        logInfo "[${groupLabel}] ${evt.displayName} turned ${evt.value} (must stay ${targetState})"

        if (state.powerOutage && targetState == "on") {
            logDebug "[${groupLabel}] Power outage active — skipping recovery scheduling"
            return
        }

        int delaySecs = getGroupGracePeriodSeconds(groupNum)
        logSched "[${groupLabel}] Scheduling recovery check in ${getGroupGracePeriodLabel(groupNum)}"
        runIn(delaySecs, "startRecovery", [data: [groupNum: groupNum], overwrite: false, misfire: "ignore"])
    }
}

void switchRestoredHandler(evt) {
    checkVersion()
    String devId = evt.device.id.toString()
    // Determine which target state this event restores TO
    String restoredTarget = evt.value
    List<Integer> groups = findGroupsForDevice(devId, restoredTarget)
    if (groups && isPaused(devId)) {
        resumeSwitch(devId, "turned back ${evt.value}")
        schedulePauseEnd()
    }

    groups.each { Integer groupNum ->
        String groupLabel = getGroupLabel(groupNum)
        logWarn "[${groupLabel}] ${evt.displayName} turned back ${evt.value}"

        List devices = getGroupDevices(groupNum)
        String targetState = getGroupTargetState(groupNum)
        List actionable = getActionableSwitches(devices, targetState)
        if (!actionable.isEmpty()) return

        Map gs = getGroupState(groupNum)
        if (gs.recoveryActive) {
            logInfo "[${groupLabel}] All switches are back ${targetState} — recovery complete${getPausedNote()}"
        }
        gs.recoveryActive = false
        gs.gaveUp = false
        gs.retryCount = 0
        saveGroupState(groupNum, gs)
    }
}

// ── Power Outage Handlers ────────────────────────────────────────────────────

void outageIndicatorSwitchHandler(evt) {
    checkVersion()
    if (evt.value == "on") {
        powerOutageStarted()
    } else {
        powerOutageEnded()
    }
}

void outageIndicatorPowerHandler(evt) {
    checkVersion()
    if (evt.value != "mains") {
        powerOutageStarted()
    } else {
        powerOutageEnded()
    }
}

// ── Power Outage Logic ───────────────────────────────────────────────────────

private void powerOutageStarted() {
    if (state.powerOutage) return
    state.powerOutage = true
    logWarn "Power outage detected — pausing stay-on recovery and load monitoring"

    // Mark all must-stay-on groups as not recovering and clear load state
    List<Integer> groups = (List<Integer>)(state.groups ?: [])
    Map allGroupState = (Map)(state.groupState ?: [:])
    groups.each { Integer groupNum ->
        if (getGroupTargetState(groupNum) == "on") {
            String key = groupNum.toString()
            Map gs = (Map)(allGroupState[key] ?: [:])
            gs.recoveryActive = false
            gs.retryCount = 0
            gs.lowLoadDevices = [:]
            allGroupState[key] = gs
        }
    }
    state.groupState = allGroupState
}

private void powerOutageEnded() {
    if (!state.powerOutage) return
    state.powerOutage = false
    logWarn "Power restored — refreshing and re-evaluating monitored switches"

    List allSwitches = getAllMonitoredSwitches()
    List refreshable = allSwitches.findAll { it.hasCommand("refresh") }
    if (refreshable) {
        logTrace "Refreshing ${refreshable.size()} switch(es)"
        refreshable.each { it.refresh() }
    }
    runIn(POST_OUTAGE_REFRESH_DELAY_SECONDS, "postOutageCheck", [misfire: "ignore"])
}

void postOutageCheck() {
    checkVersion()
    evaluateGroups("Power restored")
}

// ── Pause ────────────────────────────────────────────────────────────────────

// state.pausedSwitches: device id -> end of the pause (epoch ms). A pause whose end has passed no
// longer counts, even if its job was lost.
private boolean isPaused(String devId) {
    Long until = ((Map)(state.pausedSwitches ?: [:]))[devId] as Long
    return until != null && until > now()
}

private List getPausedSwitches() {
    return getAllMonitoredSwitches().findAll { isPaused(it.id.toString()) }
}

private String getPausedNote() {
    int count = getPausedSwitches().size()
    return count ? " (${count} paused)" : ""
}

private void pauseSwitches(List<String> devIds, int hours) {
    long until = now() + hours * 3600000L
    Map paused = (Map)(state.pausedSwitches ?: [:])
    getAllMonitoredSwitches().findAll { devIds.contains(it.id.toString()) }.each { dev ->
        String devId = dev.id.toString()
        paused[devId] = until
        findLoadMonitoringGroupsForDevice(devId).each { Integer groupNum ->
            Map gs = getGroupState(groupNum)
            Map lowLoad = (Map)(gs.lowLoadDevices ?: [:])
            lowLoad.remove(devId)
            gs.lowLoadDevices = lowLoad
            saveGroupState(groupNum, gs)
        }
        logInfo "${dev.displayName} paused for ${hours} hour(s)"
    }
    state.pausedSwitches = paused
    schedulePauseEnd()
}

// One job, for the pause that ends first.
private void schedulePauseEnd() {
    Map paused = (Map)(state.pausedSwitches ?: [:])
    if (paused.isEmpty()) {
        unschedule("endExpiredPauses")
        return
    }
    long soonest = paused.values().collect { it as long }.min()
    runIn(Math.max(1, (int) Math.ceil((soonest - now()) / 1000.0)), "endExpiredPauses", [misfire: "ignore"])
}

void endExpiredPauses() {
    checkVersion()
    dropExpiredPauses().each { String devId -> resumeSwitch(devId, "time is up") }
    schedulePauseEnd()
}

private List<String> dropExpiredPauses() {
    Map paused = (Map)(state.pausedSwitches ?: [:])
    List<String> expired = paused.findAll { (it.value as long) <= now() }.collect { it.key.toString() }
    expired.each { paused.remove(it) }
    state.pausedSwitches = paused
    return expired
}

// Ends a switch's pause. In the wrong state it is corrected now, or once its grace period has run.
private void resumeSwitch(String devId, String reason) {
    Map paused = (Map)(state.pausedSwitches ?: [:])
    paused.remove(devId)
    state.pausedSwitches = paused

    List<Integer> groups = ((List<Integer>)(state.groups ?: [])).findAll { Integer groupNum ->
        getGroupDevices(groupNum)?.any { it.id.toString() == devId }
    }
    groups.eachWithIndex { Integer groupNum, int idx ->
        List devices = getGroupDevices(groupNum).findAll { it.id.toString() == devId }
        if (idx == 0) logInfo "${devices[0].displayName}: pause ended (${reason})"
        getActionableSwitches(devices, getGroupTargetState(groupNum)).each { dev ->
            Long sinceMs = dev.currentState("switch")?.date?.time as Long
            long graceMs = getGroupGracePeriodSeconds(groupNum) * 1000L
            long nowMs = now()
            Map data = [groupNum: groupNum, pauseEnded: true]
            if (graceElapsed(sinceMs, nowMs, graceMs)) {
                startRecovery(data)
            } else {
                int delaySecs = (int) Math.ceil((graceMs - (nowMs - sinceMs)) / 1000.0)
                runIn(delaySecs, "startRecovery", [data: data, overwrite: false, misfire: "ignore"])
            }
        }
        if (!state.powerOutage && getGroupTargetState(groupNum) == "on" && getBoolGroupSetting(groupNum, "enableLoadMonitoring")) {
            evaluateGroupLoad(groupNum)
        }
    }
}

// Cron every 30 min: a switch past its grace period with no live recovery chain (a lost job, an
// exception before the re-arm) gets one. A group that gave up stays given up, as before.
void recoveryWatchdog() {
    checkVersion()
    if (state.pausedSwitches) endExpiredPauses()
    long nowMs = now()
    ((List<Integer>)(state.groups ?: [])).each { Integer groupNum ->
        String targetState = getGroupTargetState(groupNum)
        if (state.powerOutage && targetState == "on") return
        long graceMs = getGroupGracePeriodSeconds(groupNum) * 1000L
        List due = getActionableSwitches(getGroupDevices(groupNum), targetState)
            .findAll { graceElapsed(it.currentState("switch")?.date?.time as Long, nowMs, graceMs) }
        if (due.isEmpty()) return
        Map gs = getGroupState(groupNum)
        if (gs.gaveUp) return
        if (gs.recoveryActive && !recoveryStale(gs.recoveryStepAt as Long, nowMs, recoveryLongestWaitMs(groupNum))) return
        logWarn "[${getGroupLabel(groupNum)}] ${due.collect { it.displayName }.join(', ')} not ${targetState} and no recovery running — starting one"
        startRecovery([groupNum: groupNum])
    }
}

// A recovery chain records the time of each step. One whose next step is overdue by more than its
// longest wait plus 5 min lost that step and no longer blocks a new chain. No recorded time counts as lost.
static boolean recoveryStale(Long stepAtMs, long nowMs, long longestWaitMs) {
    return stepAtMs == null || nowMs - stepAtMs > longestWaitMs + 300000L
}

// The longest wait between two steps of a group's recovery chain.
private long recoveryLongestWaitMs(int groupNum) {
    return 1000L * Math.max(getIntGroupSetting(groupNum, "verifyDelay", DEFAULT_VERIFY_DELAY_SECONDS),
                            getIntGroupSetting(groupNum, "retryInterval", DEFAULT_RETRY_INTERVAL_SECONDS))
}

// ── Recovery Logic (Unified) ─────────────────────────────────────────────────

// True once a switch has been in its wrong state for the full grace period. A switch with no
// recorded change time counts as due. The slack absorbs the gap between the event date and the
// moment its job was scheduled.
static boolean graceElapsed(Long sinceMs, long nowMs, long graceMs) {
    return sinceMs == null || nowMs - sinceMs + 1000L >= graceMs
}

// When to schedule the next low-load check, or null when a check due no later than wantAtMs is
// already pending. One live job per group; a recorded time in the past is a job that already ran.
static Long nextLoadCheckAt(Long pendingDueAtMs, long nowMs, long wantAtMs) {
    if (pendingDueAtMs != null && pendingDueAtMs > nowMs && pendingDueAtMs <= wantAtMs) return null
    return wantAtMs
}

// A check that fires before the time recorded for the group's live job is a leftover of an
// earlier schedule and does nothing; the live job reports.
static boolean isOrphanLoadCheck(Long dueAtMs, long nowMs) {
    return dueAtMs != null && dueAtMs > nowMs + 1000L
}

void startRecovery(Map data) {
    checkVersion()
    int groupNum = data.groupNum as int
    String targetState = getGroupTargetState(groupNum)
    String groupLabel = getGroupLabel(groupNum)

    if (state.powerOutage && targetState == "on") {
        logDebug "[${groupLabel}] Power outage active — deferring recovery"
        return
    }

    List devices = getGroupDevices(groupNum)
    List actionable = getActionableSwitches(devices, targetState)
    if (actionable.isEmpty()) {
        logDebug "[${groupLabel}] All switches are ${targetState} — no recovery needed"
        Map gs = getGroupState(groupNum)
        gs.recoveryActive = false
        gs.retryCount = 0
        saveGroupState(groupNum, gs)
        return
    }

    // One recovery chain per group: a second job (another switch, or a manual check) must not start a
    // parallel chain that shares the retry counter.
    Map gs = getGroupState(groupNum)
    if (gs.recoveryActive) {
        if (!recoveryStale(gs.recoveryStepAt as Long, now(), recoveryLongestWaitMs(groupNum))) {
            logDebug "[${groupLabel}] Recovery already running — nothing to start"
            return
        }
        logWarn "[${groupLabel}] The running recovery stopped without finishing — starting a new one"
    }

    // A switch that was restored and deviated again has its own job; skip it until its own grace has run.
    long graceMs = getGroupGracePeriodSeconds(groupNum) * 1000L
    long nowMs = now()
    List due = actionable.findAll { graceElapsed(it.currentState("switch")?.date?.time as Long, nowMs, graceMs) }
    if (due.isEmpty()) {
        logDebug "[${groupLabel}] No switch has been ${targetState == 'on' ? 'off' : 'on'} for the full grace period yet"
        return
    }

    String names = due.collect { it.displayName }.join(", ")
    logInfo "[${groupLabel}] ${names} stayed ${targetState == 'on' ? 'off' : 'on'} for ${getGroupGracePeriodLabel(groupNum)} — starting recovery"
    if (getBoolGroupSetting(groupNum, "notifyOnRecovery", true)) {
        String lead = data.pauseEnded ? "Pause ended: " : ""
        sendGroupNotification(groupNum, "${lead}${names} turned ${targetState == 'on' ? 'off' : 'on'} — turning back ${targetState}")
    }

    gs.recoveryActive = true
    gs.recoveryStepAt = nowMs
    gs.gaveUp = false
    gs.retryCount = 0
    saveGroupState(groupNum, gs)
    attemptRecovery(data)
}

void attemptRecovery(Map data) {
    checkVersion()
    int groupNum = data.groupNum as int
    String targetState = getGroupTargetState(groupNum)
    String groupLabel = getGroupLabel(groupNum)

    if (state.powerOutage && targetState == "on") {
        logDebug "[${groupLabel}] Power outage active — suspending recovery"
        Map gs = getGroupState(groupNum)
        gs.recoveryActive = false
        gs.retryCount = 0
        saveGroupState(groupNum, gs)
        return
    }

    List devices = getGroupDevices(groupNum)
    List actionable = getActionableSwitches(devices, targetState)
    if (actionable.isEmpty()) {
        logInfo "[${groupLabel}] All switches are ${targetState} — recovery complete${getPausedNote()}"
        Map gs = getGroupState(groupNum)
        gs.recoveryActive = false
        gs.retryCount = 0
        saveGroupState(groupNum, gs)
        return
    }

    Map gs = getGroupState(groupNum)
    int count = ((int)(gs.retryCount ?: 0)) + 1
    gs.retryCount = count
    gs.recoveryStepAt = now()
    saveGroupState(groupNum, gs)

    int max = getIntGroupSetting(groupNum, "maxRetries", DEFAULT_MAX_RETRIES)

    if (max > 0 && count > max) {
        String names = actionable.collect { it.displayName }.join(", ")
        String msg = "Giving up on turning ${targetState} ${names} after ${max} attempt(s)"
        logError "[${groupLabel}] ${msg}"
        if (getBoolGroupSetting(groupNum, "notifyOnFailure", true)) {
            sendGroupNotification(groupNum, msg)
        }
        gs.recoveryActive = false
        gs.gaveUp = true    // the watchdog leaves it alone until the switch changes or a new chain starts
        gs.retryCount = 0
        saveGroupState(groupNum, gs)
        return
    }

    String names = actionable.collect { it.displayName }.join(", ")
    String countStr = max > 0 ? "${count}/${max}" : "${count}"
    logDebug "[${groupLabel}] Turning ${targetState}: ${names} (attempt ${countStr})"
    actionable.each { targetState == "on" ? it.on() : it.off() }

    int delay = getIntGroupSetting(groupNum, "verifyDelay", DEFAULT_VERIFY_DELAY_SECONDS)
    runIn(delay, "verifyRecovery", [data: data, overwrite: false, misfire: "ignore"])
}

void verifyRecovery(Map data) {
    checkVersion()
    int groupNum = data.groupNum as int
    String targetState = getGroupTargetState(groupNum)
    String groupLabel = getGroupLabel(groupNum)

    List devices = getGroupDevices(groupNum)
    List actionable = getActionableSwitches(devices, targetState)
    if (actionable.isEmpty()) {
        logInfo "[${groupLabel}] All switches verified ${targetState} — recovery complete${getPausedNote()}"
        Map gs = getGroupState(groupNum)
        gs.recoveryActive = false
        gs.retryCount = 0
        saveGroupState(groupNum, gs)
        return
    }

    Map gs = getGroupState(groupNum)
    String names = actionable.collect { it.displayName }.join(", ")
    logWarn "[${groupLabel}] ${names} did not turn back ${targetState} (attempt ${gs.retryCount})"
    if (getBoolGroupSetting(groupNum, "notifyOnFailure", true)) {
        sendGroupNotification(groupNum, "${names} did not turn back ${targetState}!")
    }

    gs.recoveryStepAt = now()
    saveGroupState(groupNum, gs)
    int interval = getIntGroupSetting(groupNum, "retryInterval", DEFAULT_RETRY_INTERVAL_SECONDS)
    runIn(interval, "attemptRecovery", [data: data, overwrite: false, misfire: "ignore"])
}

// ── Load Monitoring ──────────────────────────────────────────────────────────

void powerHandler(evt) {
    checkVersion()
    if (state.powerOutage) return

    String devId = evt.device.id.toString()
    if (isPaused(devId)) return
    List<Integer> groups = findLoadMonitoringGroupsForDevice(devId)

    groups.each { Integer groupNum ->
        String groupLabel = getGroupLabel(groupNum)
        BigDecimal threshold = getDecimalGroupSetting(groupNum, "minLoadWatts", 0)
        if (threshold <= 0) return

        if (evt.device.currentSwitch == "off") return

        BigDecimal power = evt.numberValue
        Map gs = getGroupState(groupNum)
        Map lowLoad = (Map)(gs.lowLoadDevices ?: [:])

        if (power < threshold) {
            if (!lowLoad.containsKey(devId)) {
                logTrace "[${groupLabel}] ${evt.displayName} load ${power}W below threshold ${threshold}W — starting grace period"
                lowLoad[devId] = now()
                gs.lowLoadDevices = lowLoad
                saveGroupState(groupNum, gs)
                int graceMinutes = getIntGroupSetting(groupNum, "loadGraceMinutes", DEFAULT_LOAD_GRACE_MINUTES)
                scheduleLoadCheck(groupNum, graceMinutes * 60000L)
            }
        } else {
            if (lowLoad.containsKey(devId)) {
                logTrace "[${groupLabel}] ${evt.displayName} load recovered to ${power}W (threshold ${threshold}W)"
                lowLoad.remove(devId)
                gs.lowLoadDevices = lowLoad
                saveGroupState(groupNum, gs)
            }
        }
    }
}

private void evaluateGroupLoad(int groupNum) {
    List devices = getGroupDevices(groupNum)
    if (!devices) return

    Map gs = getGroupState(groupNum)
    Map lowLoad = (Map)(gs.lowLoadDevices ?: [:])
    long nowMs = now()

    BigDecimal threshold = getDecimalGroupSetting(groupNum, "minLoadWatts", 0)
    if (threshold <= 0) return

    devices.findAll { it.hasCapability("PowerMeter") }.each { dev ->
        String devId = dev.id.toString()
        if (dev.currentSwitch == "off" || isPaused(devId)) return
        BigDecimal currentPower = dev.currentValue("power") as BigDecimal
        if (currentPower != null && currentPower < threshold) {
            if (!lowLoad.containsKey(devId)) {
                logTrace "[${getGroupLabel(groupNum)}] ${dev.displayName} load ${currentPower}W below threshold ${threshold}W"
                lowLoad[devId] = nowMs
            }
        } else {
            lowLoad.remove(devId)
        }
    }
    gs.lowLoadDevices = lowLoad
    saveGroupState(groupNum, gs)

    if (!lowLoad.isEmpty()) {
        int delaySecs = getIntGroupSetting(groupNum, "loadGraceMinutes", DEFAULT_LOAD_GRACE_MINUTES) * 60
        logTrace "[${getGroupLabel(groupNum)}] Scheduling low-load check — ${lowLoad.size()} device(s) tracked"
        scheduleLoadCheck(groupNum, delaySecs * 1000L)
    }
}

// One pending checkLowLoad per group. overwrite: false keeps the other groups' jobs, so the group's
// live job time is recorded in its state and a new one is added only when it would fire sooner.
private void scheduleLoadCheck(int groupNum, long delayMs) {
    Map gs = getGroupState(groupNum)
    long nowMs = now()
    Long at = nextLoadCheckAt(gs.loadCheckDueAt as Long, nowMs, nowMs + delayMs)
    if (at == null) return
    gs.loadCheckDueAt = at
    saveGroupState(groupNum, gs)
    runIn(Math.max(1, (int) Math.ceil((at - nowMs) / 1000.0)), "checkLowLoad", [data: [groupNum: groupNum], overwrite: false, misfire: "ignore"])
}

void checkLowLoad(Map data) {
    checkVersion()
    int groupNum = data.groupNum as int
    String groupLabel = getGroupLabel(groupNum)

    if (state.powerOutage) {
        Map gs = getGroupState(groupNum)
        gs.lowLoadDevices = [:]
        saveGroupState(groupNum, gs)
        return
    }
    if (!getBoolGroupSetting(groupNum, "enableLoadMonitoring")) return

    Map gs = getGroupState(groupNum)
    long nowMs = now()
    if (isOrphanLoadCheck(gs.loadCheckDueAt as Long, nowMs)) {
        logTrace "[${groupLabel}] Low-load check superseded by a sooner one — skipping"
        return
    }
    Map lowLoadDevices = (Map)(gs.lowLoadDevices ?: [:])
    if (lowLoadDevices.isEmpty()) return

    List devices = getGroupDevices(groupNum)
    BigDecimal threshold = getDecimalGroupSetting(groupNum, "minLoadWatts", 0)
    long graceMs = getIntGroupSetting(groupNum, "loadGraceMinutes", DEFAULT_LOAD_GRACE_MINUTES) * 60000L
    List lowNames = []
    List recovered = []
    long soonestRemainingMs = Long.MAX_VALUE

    lowLoadDevices.each { String devId, timestamp ->
        DeviceWrapper dev = (DeviceWrapper) devices?.find { it.id.toString() == devId }
        if (!dev) {
            recovered << devId
            return
        }

        if (dev.currentSwitch == "off" || isPaused(devId)) {
            recovered << devId
            return
        }

        BigDecimal currentPower = dev.currentValue("power") as BigDecimal
        if (currentPower != null && currentPower < threshold) {
            // Low for less than its own grace period: its own check will report it.
            if (!graceElapsed(timestamp as Long, nowMs, graceMs)) {
                soonestRemainingMs = Math.min(soonestRemainingMs, graceMs - (nowMs - (timestamp as Long)))
                return
            }
            lowNames << "${dev.displayName} (${currentPower}W < ${threshold}W)"
        } else {
            logTrace "[${groupLabel}] ${dev.displayName} load recovered to ${currentPower}W"
            recovered << devId
        }
    }

    recovered.each { lowLoadDevices.remove(it) }
    gs.lowLoadDevices = lowLoadDevices
    saveGroupState(groupNum, gs)

    if (lowNames) {
        String msg = "Low load detected: ${lowNames.join(', ')}"
        logWarn "[${groupLabel}] ${msg}"
        if (getBoolGroupSetting(groupNum, "notifyOnLowLoad", true)) {
            sendGroupNotification(groupNum, msg)
        }
        int reminderMinutes = getIntGroupSetting(groupNum, "loadReminderMinutes", DEFAULT_LOAD_REMINDER_MINUTES)
        scheduleLoadCheck(groupNum, Math.min(reminderMinutes * 60000L, soonestRemainingMs))
    } else if (soonestRemainingMs != Long.MAX_VALUE) {
        scheduleLoadCheck(groupNum, soonestRemainingMs)
    } else if (lowLoadDevices.isEmpty()) {
        logTrace "[${groupLabel}] All loads recovered — load monitoring clear"
    }
}

// ── Evaluation ───────────────────────────────────────────────────────────────

private void evaluateGroups(String context) {
    List<Integer> groups = (List<Integer>)(state.groups ?: [])
    boolean anyActionable = false

    groups.each { Integer groupNum ->
        List devices = getGroupDevices(groupNum)
        if (!devices) return
        String targetState = getGroupTargetState(groupNum)
        anyActionable |= evaluateGroupSwitches(groupNum, devices, targetState, context)
    }

    // Evaluate load for all applicable groups
    if (!state.powerOutage) {
        groups.each { Integer groupNum ->
            if (getGroupTargetState(groupNum) == "on" && getBoolGroupSetting(groupNum, "enableLoadMonitoring")) {
                evaluateGroupLoad(groupNum)
            }
        }
    }

    if (!anyActionable) {
        logInfo "${context}: all monitored switches are in their target state${getPausedNote()}"
    }
}

private boolean evaluateGroupSwitches(int groupNum, List devices, String targetState, String context) {
    List actionable = getActionableSwitches(devices, targetState)
    if (actionable.isEmpty()) return false

    String groupLabel = getGroupLabel(groupNum)
    String wrongState = (targetState == "on") ? "off" : "on"
    long gracePeriodMs = getGroupGracePeriodSeconds(groupNum) * 1000L
    long nowMs = now()

    List immediate = []
    int soonestDelaySecs = Integer.MAX_VALUE

    actionable.each { dev ->
        Long sinceMs = dev.currentState("switch")?.date?.time
        if (sinceMs) {
            long durationMs = nowMs - sinceMs
            long remainingMs = gracePeriodMs - durationMs
            if (remainingMs <= 0) {
                immediate << dev
            } else {
                int remainingSecs = (int) Math.ceil(remainingMs / 1000.0)
                logTrace "[${groupLabel}] ${context}: ${dev.displayName} turned ${wrongState} ${durationMs.intdiv(1000)}s ago — scheduling check in ${remainingSecs}s"
                if (remainingSecs < soonestDelaySecs) {
                    soonestDelaySecs = remainingSecs
                }
            }
        } else {
            immediate << dev
        }
    }

    // One recovery chain per group, as startRecovery: a manual check, the startup check or a power-restored
    // check must not add a chain, repeat the notification or reset the retry count of a live one.
    Map running = getGroupState(groupNum)
    boolean chainLive = running.recoveryActive && !recoveryStale(running.recoveryStepAt as Long, nowMs, recoveryLongestWaitMs(groupNum))
    if (immediate && chainLive) {
        logDebug "[${groupLabel}] ${context}: recovery already running — not starting another"
    } else if (immediate) {
        String names = immediate.collect { it.displayName }.join(", ")
        String action = (targetState == "on") ? "turning back on" : "turning back off"
        logWarn "[${groupLabel}] ${context}: ${names} ${wrongState} past grace period — starting recovery"
        if (getBoolGroupSetting(groupNum, "notifyOnRecovery", true)) {
            sendGroupNotification(groupNum, "${names} found ${wrongState} — ${action}")
        }
        Map gs = getGroupState(groupNum)
        gs.recoveryActive = true
        gs.recoveryStepAt = nowMs
        gs.gaveUp = false
        gs.retryCount = 0
        saveGroupState(groupNum, gs)
        attemptRecovery([groupNum: groupNum])
    }

    if (soonestDelaySecs < Integer.MAX_VALUE) {
        logTrace "[${groupLabel}] ${context}: scheduling delayed check in ${soonestDelaySecs}s for recently changed switches"
        runIn(soonestDelaySecs, "startRecovery", [data: [groupNum: groupNum], overwrite: false, misfire: "ignore"])
    }

    return true
}

// ── Migration ────────────────────────────────────────────────────────────────

private void migrateFromV2IfNeeded() {
    if (state.groups != null) return
    if (!settings.switchesOn && !settings.switchesOff && !settings.switches) {
        state.groups = []
        state.groupState = [:]
        return
    }

    logWarn "Migrating from v2 to v3 multi-group format"
    List<Integer> groups = []
    int nextGroup = 1

    if (settings.switchesOn) {
        int g = nextGroup
        groups << g
        app.updateSetting("group${g}.targetState", [type: "enum", value: "on"])
        app.updateSetting("group${g}.devices", [type: "capability.switch", value: settings.switchesOn])
        app.updateSetting("group${g}.label", [type: "text", value: "Must Stay On"])
        migrateTimingSettings(g)
        migrateNotificationSettings(g)
        migrateLoadMonitoringSettings(g, settings.switchesOn)
        nextGroup++
    }

    if (settings.switchesOff) {
        int g = nextGroup
        groups << g
        app.updateSetting("group${g}.targetState", [type: "enum", value: "off"])
        app.updateSetting("group${g}.devices", [type: "capability.switch", value: settings.switchesOff])
        app.updateSetting("group${g}.label", [type: "text", value: "Must Stay Off"])
        migrateTimingSettings(g)
        migrateNotificationSettings(g)
        nextGroup++
    }

    state.groups = groups
    state.groupState = [:]

    // Clean up old flat settings
    ["switchesOn", "switchesOff", "switches", "graceMinutes", "graceSeconds", "retryInterval",
     "verifyDelay", "maxRetries", "notifyDevices", "notifyOnRecovery", "notifyOnFailure",
     "notifyOnLowLoad", "enableLoadMonitoring", "loadGraceMinutes", "loadReminderMinutes"].each {
        app.removeSetting(it)
    }
    settings.keySet().findAll { ((String) it).startsWith("minLoadWatts_") }.each {
        app.removeSetting(it)
    }

    // Clean old state
    state.remove("recoveryActiveOn")
    state.remove("retryCountOn")
    state.remove("recoveryActiveOff")
    state.remove("retryCountOff")
    state.remove("lowLoadDevices")

    logWarn "Migration complete: created ${groups.size()} group(s)"
}

private void migrateTimingSettings(int g) {
    String prefix = "group${g}"
    if (settings.graceMinutes != null) app.updateSetting("${prefix}.graceMinutes", [type: "number", value: settings.graceMinutes])
    if (settings.graceSeconds != null) app.updateSetting("${prefix}.graceSeconds", [type: "number", value: settings.graceSeconds])
    if (settings.retryInterval != null) app.updateSetting("${prefix}.retryInterval", [type: "number", value: settings.retryInterval])
    if (settings.verifyDelay != null) app.updateSetting("${prefix}.verifyDelay", [type: "number", value: settings.verifyDelay])
    if (settings.maxRetries != null) app.updateSetting("${prefix}.maxRetries", [type: "number", value: settings.maxRetries])
}

private void migrateNotificationSettings(int g) {
    String prefix = "group${g}"
    if (settings.notifyDevices != null) app.updateSetting("${prefix}.notifyDevices", [type: "capability.notification", value: settings.notifyDevices])
    if (settings.notifyOnRecovery != null) app.updateSetting("${prefix}.notifyOnRecovery", [type: "bool", value: settings.notifyOnRecovery])
    if (settings.notifyOnFailure != null) app.updateSetting("${prefix}.notifyOnFailure", [type: "bool", value: settings.notifyOnFailure])
    if (settings.notifyOnLowLoad != null) app.updateSetting("${prefix}.notifyOnLowLoad", [type: "bool", value: settings.notifyOnLowLoad])
}

private void migrateLoadMonitoringSettings(int g, List devices) {
    String prefix = "group${g}"
    if (settings.enableLoadMonitoring != null) app.updateSetting("${prefix}.enableLoadMonitoring", [type: "bool", value: settings.enableLoadMonitoring])
    if (settings.loadGraceMinutes != null) app.updateSetting("${prefix}.loadGraceMinutes", [type: "number", value: settings.loadGraceMinutes])
    if (settings.loadReminderMinutes != null) app.updateSetting("${prefix}.loadReminderMinutes", [type: "number", value: settings.loadReminderMinutes])
    // Consolidate per-device thresholds into a single group threshold (use the max)
    BigDecimal maxThreshold = 0
    devices.each { dev ->
        String key = "minLoadWatts_${dev.id}"
        if (settings[key] != null) {
            BigDecimal val = settings[key] as BigDecimal
            if (val > maxThreshold) maxThreshold = val
        }
    }
    if (maxThreshold > 0) {
        app.updateSetting("${prefix}.minLoadWatts", [type: "decimal", value: maxThreshold])
    }
}

// ── Helpers ──────────────────────────────────────────────────────────────────

private List getActionableSwitches(List devices, String targetState) {
    if (!devices) return []
    String wrongState = (targetState == "on") ? "off" : "on"
    return devices.findAll { it.currentSwitch == wrongState && !isPaused(it.id.toString()) }
}

private List<Integer> findGroupsForDevice(String deviceId, String targetState) {
    List<Integer> groups = (List<Integer>)(state.groups ?: [])
    return groups.findAll { Integer groupNum ->
        if (getGroupTargetState(groupNum) != targetState) return false
        List devices = getGroupDevices(groupNum)
        return devices?.any { it.id.toString() == deviceId }
    }
}

private List<Integer> findLoadMonitoringGroupsForDevice(String deviceId) {
    List<Integer> groups = (List<Integer>)(state.groups ?: [])
    return groups.findAll { Integer groupNum ->
        if (getGroupTargetState(groupNum) != "on") return false
        if (!getBoolGroupSetting(groupNum, "enableLoadMonitoring")) return false
        List devices = getGroupDevices(groupNum)
        return devices?.any { it.id.toString() == deviceId }
    }
}

private List<Map> getWrongStateDevices() {
    List<Integer> groups = (List<Integer>)(state.groups ?: [])
    Set seen = [] as Set
    List<Map> result = []
    groups.each { Integer groupNum ->
        String targetState = getGroupTargetState(groupNum)
        List devices = getGroupDevices(groupNum)
        devices?.each { dev ->
            if (dev.currentSwitch != targetState && seen.add(dev.id)) {
                result << [deviceId: dev.id.toString(), displayName: dev.displayName, targetState: targetState]
            }
        }
    }
    return result
}

private List getAllMonitoredSwitches() {
    List<Integer> groups = (List<Integer>)(state.groups ?: [])
    Set seen = [] as Set
    List all = []
    groups.each { Integer groupNum ->
        List devices = getGroupDevices(groupNum)
        devices?.each { dev ->
            if (seen.add(dev.id)) all << dev
        }
    }
    return all
}

private boolean isOutageActive() {
    if (outageIndicatorSwitch?.currentSwitch == "on") return true
    if (outageIndicatorPower && outageIndicatorPower.currentValue("powerSource") != "mains") return true
    return false
}

private void removeSettingsForGroup(int groupNum) {
    String prefix = "group${groupNum}."
    List<String> toRemove = settings.keySet().findAll { ((String) it).startsWith(prefix) }.toList()
    logDebug "Removing ${toRemove.size()} settings for group ${groupNum}"
    toRemove.each { app.removeSetting(it) }
}

// ── Group Setting Accessors ──────────────────────────────────────────────────

private List getGroupDevices(int groupNum) {
    return (List) settings["group${groupNum}.devices"]
}

private String getGroupTargetState(int groupNum) {
    return (String)(settings["group${groupNum}.targetState"] ?: "on")
}

private String getGroupLabel(int groupNum) {
    String label = settings["group${groupNum}.label"]
    return label ?: "Group ${groupNum}"
}

private int getIntGroupSetting(int groupNum, String name, int defaultValue) {
    def val = settings["group${groupNum}.${name}"]
    return val != null ? val as int : defaultValue
}

private BigDecimal getDecimalGroupSetting(int groupNum, String name, BigDecimal defaultValue) {
    def val = settings["group${groupNum}.${name}"]
    return val != null ? val as BigDecimal : defaultValue
}

private boolean getBoolGroupSetting(int groupNum, String name, boolean defaultValue = false) {
    def val = settings["group${groupNum}.${name}"]
    return val != null ? val as boolean : defaultValue
}

private int getGroupGracePeriodSeconds(int groupNum) {
    int minutes = getIntGroupSetting(groupNum, "graceMinutes", DEFAULT_GRACE_MINUTES)
    int seconds = getIntGroupSetting(groupNum, "graceSeconds", DEFAULT_GRACE_SECONDS)
    return Math.max(minutes * 60 + seconds, 1)
}

private String getGroupGracePeriodLabel(int groupNum) {
    int minutes = getIntGroupSetting(groupNum, "graceMinutes", DEFAULT_GRACE_MINUTES)
    int seconds = getIntGroupSetting(groupNum, "graceSeconds", DEFAULT_GRACE_SECONDS)
    if (minutes > 0 && seconds > 0) return "${minutes}m ${seconds}s"
    if (minutes > 0) return "${minutes} minute(s)"
    return "${seconds} second(s)"
}

// ── Group State Accessors ────────────────────────────────────────────────────

private Map getGroupState(int groupNum) {
    Map allGroupState = (Map)(state.groupState ?: [:])
    String key = groupNum.toString()
    if (!allGroupState.containsKey(key)) {
        allGroupState[key] = [recoveryActive: false, retryCount: 0, lowLoadDevices: [:]]
        state.groupState = allGroupState
    }
    return (Map) allGroupState[key]
}

private void saveGroupState(int groupNum, Map gs) {
    Map allGroupState = (Map)(state.groupState ?: [:])
    allGroupState[groupNum.toString()] = gs
    state.groupState = allGroupState
}

// ── Notification ─────────────────────────────────────────────────────────────

private void sendGroupNotification(int groupNum, String msg) {
    List notifyDevices = (List) settings["group${groupNum}.notifyDevices"]
    if (notifyDevices) {
        String prefix = (String) settings["group${groupNum}.notifyPrefix"]
        String text = prefix ? "${prefix} ${msg}" : msg
        notifyDevices.each { it.deviceNotification(text) }
    }
}

// ── Status Display ───────────────────────────────────────────────────────────

private String getStatusText() {
    List<Integer> groups = (List<Integer>)(state.groups ?: [])
    if (groups.isEmpty()) return "No groups configured"

    int totalDevices = groups.sum { Integer gn -> getGroupDevices(gn)?.size() ?: 0 } ?: 0
    if (totalDevices == 0) return "No devices configured in any group"

    StringBuilder sb = new StringBuilder()
    long nowMs = now()

    if (state.powerOutage) {
        sb.append("<b>Power outage active</b> — stay-on recovery paused<br/><br/>")
    }

    groups.each { Integer groupNum ->
        List devices = getGroupDevices(groupNum)
        if (!devices) return

        String groupLabel = getGroupLabel(groupNum)
        String targetState = getGroupTargetState(groupNum)
        Map gs = getGroupState(groupNum)
        boolean loadMonitoring = (targetState == "on" && getBoolGroupSetting(groupNum, "enableLoadMonitoring"))

        BigDecimal threshold = loadMonitoring ? getDecimalGroupSetting(groupNum, "minLoadWatts", 0) : 0
        sb.append("<b>${escapeHtml(groupLabel)}</b> — must stay ${targetState.toUpperCase()}")
        if (loadMonitoring && threshold > 0) {
            sb.append(" (min load: ${threshold}W)")
        }
        if (gs.recoveryActive) {
            sb.append(" <span style=\"color:var(--hubitat-validation-color, #d32f2f)\">(recovery in progress, attempt ${gs.retryCount})</span>")
        }
        sb.append("<br/>")

        sb.append('<table style="width:100%;border-collapse:collapse;font-size:14px">')
        sb.append('<tr style="border-bottom:2px solid var(--surface-border);text-align:left">')
        sb.append('<th style="padding:4px 8px">Device</th>')
        sb.append('<th style="padding:4px 8px">State</th>')
        if (loadMonitoring) {
            sb.append('<th style="padding:4px 8px">Load</th>')
        }
        sb.append('</tr>')

        Map lowLoadDevices = (Map)(gs.lowLoadDevices ?: [:])

        devices.each { dev ->
            String devId = dev.id.toString()
            boolean paused = isPaused(devId)
            String current = dev.currentSwitch
            boolean isWrong = current != null && current != targetState && !paused
            boolean hasPower = dev.hasCapability("PowerMeter")
            BigDecimal power = hasPower ? dev.currentValue("power") as BigDecimal : null
            boolean isLowLoad = lowLoadDevices.containsKey(devId)

            String stateCell = isWrong ?
                "<span style=\"color:var(--hubitat-validation-color, #d32f2f)\"><b>${current.toUpperCase()}</b>${durationSince(' for ', dev.currentState("switch")?.date?.time as Long, nowMs)}</span>" :
                "<span style=\"color:var(--hubitat-success-color, #356700)\">${current}</span>"
            if (current == null) stateCell = "no report"    // the switch has never sent its state

            if (paused) {
                long until = ((Map) state.pausedSwitches)[devId] as long
                stateCell = "${current ?: 'no report'} (paused until ${new Date(until).format('MMM d HH:mm', location.timeZone)})"
            }

            String rowStyle = (isWrong || isLowLoad) ? ' style="background:color-mix(in srgb, var(--hubitat-validation-color, #d32f2f) 12%, transparent)"' : ''
            sb.append("<tr${rowStyle}>")
            sb.append("<td style=\"padding:4px 8px\"><a href=\"/device/edit/${dev.id}\" target=\"_blank\">${escapeHtml(dev.displayName)}</a></td>")
            sb.append("<td style=\"padding:4px 8px\">${stateCell}</td>")
            if (loadMonitoring) {
                String loadCell = "n/a"
                String loadTip = "This switch does not measure power"
                if (hasPower && power != null) {
                    loadCell = isLowLoad ? "<span style=\"color:var(--hubitat-validation-color, #d32f2f)\"><b>${power}W</b>${durationSince(', low for ', lowLoadDevices[devId] as Long, nowMs)}</span>" : "${power}W"
                    // The state date moves only when the value changes; lastActivity moves on any event, repeats included.
                    loadTip = "Load last changed: ${tipTime(dev.currentState("power")?.date)}. Device last active: ${tipTime(dev.getLastActivity())}."
                } else if (hasPower) {
                    loadCell = "no report"
                    loadTip = "Measures power, but has not sent a value yet"
                }
                sb.append("<td style=\"padding:4px 8px\"><span title=\"${escapeHtml(loadTip)}\" style=\"cursor:help\">${loadCell}</span></td>")
            }
            sb.append('</tr>')
        }

        sb.append('</table><br/>')
    }

    sb.append("<i style=\"font-size:12px\">Last updated: ${new Date().format('yyyy-MM-dd HH:mm:ss')}</i>")
    return sb.toString()
}

// Labels and device names reach the admin page as HTML; escape them before they are interpolated.
private static String escapeHtml(Object v) {
    return (v == null ? "" : v.toString()).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace('"', "&quot;").replace("'", "&#39;")
}

private String tipTime(Date d) {
    return d ? d.format('MMM d HH:mm:ss', location.timeZone) : "unknown"
}

private static String durationSince(String lead, Long sinceMs, long nowMs) {
    return sinceMs ? lead + formatDuration(nowMs - sinceMs) : ""
}

@CompileStatic
private static String formatDuration(long ms) {
    long totalSecs = ms.intdiv(1000L) as long
    if (totalSecs < 60) return "${totalSecs}s"
    long totalMins = totalSecs.intdiv(60L) as long
    if (totalMins < 60) return "${totalMins}m ${totalSecs % 60}s"
    long hours = totalMins.intdiv(60L) as long
    if (hours < 24) return "${hours}h ${totalMins % 60}m"
    long days = hours.intdiv(24L) as long
    return "${days}d ${hours % 24}h"
}

void logsOff() {
    app.updateSetting("enableDebug", [value: "false", type: "bool"])
    app.updateSetting("enableTrace", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

// ── Logging (app) ─────────────────────────────────────────────────────
//   ⬇️ Evt  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${app.getLabel()}: " }

void logEvt  (String m) { if (settings.enableDebug) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (settings.enableDebug) log.debug logp('🌐') + m }
void logSched(String m) { if (settings.enableDebug) log.debug logp('⏰') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (settings.enableTrace) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${app.getLabel()}: ${m}" }
void logDebug(String m) { if (settings.enableDebug) log.debug "${app.getLabel()}: ${m}" }
