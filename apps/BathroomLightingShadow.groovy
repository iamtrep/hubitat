// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

import groovy.transform.Field
import com.hubitat.app.ChildDeviceWrapper

@Field static final String CODE_VERSION = "0.2.8"
@Field static final Integer SCORING_SCHEMA_VERSION = 1
@Field static final Integer RESOLVER_MAX_PER_TICK = 10

@Field static final List<Map> POLICIES = [
    [key: "hueOnly",     label: "Hue PIR only (baseline)",        onMethod: "policyHueOnly",     offHandler: "offCheckHueOnly",     defaultHoldSec: 300],
    [key: "fp300Hybrid", label: "FP300 motion OR presence",       onMethod: "policyFp300Hybrid", offHandler: "offCheckFp300Hybrid", defaultHoldSec: 600],
    [key: "fp300Mm",     label: "FP300 mmWave-only (presence)",   onMethod: "policyFp300Mm",     offHandler: "offCheckFp300Mm",     defaultHoldSec: 600],
    [key: "anyMotion",   label: "Any sensor fires",               onMethod: "policyAnyMotion",   offHandler: "offCheckAnyMotion",   defaultHoldSec: 600],
    [key: "composite",   label: "Composite + HFC hold",           onMethod: "policyComposite",   offHandler: "offCheckComposite",   defaultHoldSec: 1800],
]

definition(
    name: "Bathroom Lighting Shadow",
    namespace: "iamtrep",
    author: "pj",
    singleThreaded: true,
    description: "Runs multiple lighting-control policies in parallel against shared sensors, drives an auto-created virtual switch per policy, and scores each policy without touching real lights.",
    menu: "Apps", // new in platform 2.5.0
    category: "Utility",
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/BathroomLightingShadow.groovy",
    iconUrl: "",
    iconX2Url: ""
)

preferences {
    page(name: "mainPage")
    page(name: "recentEventsPage")
}

Map mainPage() {
    dynamicPage(name: "mainPage", title: "Bathroom Lighting Shadow v${CODE_VERSION}", install: true, uninstall: true) {
        section("Sensors") {
            input "hueMotion",      "capability.motionSensor",  title: "Hue PIR (over door)",                  required: false
            input "fp300Motion",    "capability.motionSensor",  title: "FP300 PIR channel",                    required: false
            input "fp300Presence",  "capability.motionSensor",  title: "FP300 mmWave channel (motion attr)",   required: false
            input "wallSwitch",     "capability.switch",        title: "Bathroom wall switch (ground truth)",  required: true
            input "doorContact",    "capability.contactSensor", title: "Bathroom door contact (optional)",     required: false
            input "hfcActive",      "capability.switch",        title: "HFC active indicator (optional)",      required: false
        }
        section("Policy hold seconds") {
            POLICIES.each { Map p ->
                input "policy_${p.key}_holdSec", "number", title: "${p.label}", defaultValue: p.defaultHoldSec
            }
        }
        section("Tunables") {
            input "wOn",     "number", title: "ON match window W_on (seconds)",            defaultValue: 60
            input "tQuiet",  "number", title: "Sensor-quiet threshold T_quiet (seconds)",  defaultValue: 60
            input "tForgot", "number", title: "User-forgot threshold T_forgot (seconds)",  defaultValue: 600
            input "tManualOverride", "number", title: "Manual-override threshold (seconds) — wall event N seconds after last motion classifies as manual override", defaultValue: 60
        }
        section("Results") {
            paragraph buildScoreTable()
            input "btnReset", "button", title: "Reset counters"
            href "recentEventsPage", title: "Recent events", description: "Last 100 entries in the ring buffer"
        }
        section("Diagnostics") {
            input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (settings.debugEnable) {
                input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
            }
        }
    }
}

Map recentEventsPage() {
    dynamicPage(name: "recentEventsPage", title: "Recent events") {
        section {
            paragraph buildRecentTable()
        }
    }
}

void installed()   { logDebug "installed()"; initialize() }
void updated() {
    logDebug "updated()"
    unsubscribe()
    unschedule()
    initialize()
    if (settings.debugEnable || settings.traceEnable) runIn(1800, "logsOff")
}
void uninstalled() {
    logDebug "uninstalled()"
    getChildDevices().each { deleteChildDevice(it.deviceNetworkId) }
}

void initialize() {
    logDebug "initialize()"
    checkVersion(false)
    checkScoringSchema()
    ensurePolicyChildren()

    if (state.observingSince == null) state.observingSince = now()
    if (state.scores == null)         state.scores = [:]
    if (state.recent == null)         state.recent = []
    if (state.policyState == null)    state.policyState = [:]
    if (state.sensorState == null)    state.sensorState = [:]
    if (state.tLastActivity == null)  state.tLastActivity = null
    if (state.tQuietSince == null)    state.tQuietSince = null
    if (state.userForgotOff == null)  state.userForgotOff = [count: 0, lapseSecSum: 0L]

    Map scores = new LinkedHashMap(state.scores as Map)
    Map policyStates = new LinkedHashMap(state.policyState as Map)
    POLICIES.each { Map p ->
        if (scores[p.key] == null) scores[p.key] = emptyScores()
        if (policyStates[p.key] == null) {
            policyStates[p.key] = [decision: "off", lastTransitionTs: null, lastOnClass: null, transitions: []]
        }
    }
    state.scores = scores
    state.policyState = policyStates

    if (hueMotion)     subscribe(hueMotion, "motion", "sensorHandler")
    if (fp300Motion)   subscribe(fp300Motion, "motion", "sensorHandler")
    if (fp300Presence) subscribe(fp300Presence, "motion", "sensorHandler")
    if (wallSwitch)    subscribe(wallSwitch, "switch", "wallSwitchHandler")
    if (doorContact)   subscribe(doorContact, "contact", "doorHandler")
    if (hfcActive)     subscribe(hfcActive, "switch", "hfcHandler")
    subscribe(location, "systemStart", "systemStartHandler")

    runIn((settings.wOn ?: 60) as Integer, "resolveUnresolvedOns")
    rearmOffHolds()
}

void systemStartHandler(evt) {
    checkVersion()
    logInfo "Hub startup detected — re-arming off-hold timers"
    rearmOffHolds()
}

// Seconds left of a hold that began when the sensors went quiet; at least 1. Without a quiet
// time the full hold applies.
static Integer remainingHoldSec(Integer holdSec, Long quietSinceMs, long nowMs) {
    if (quietSinceMs == null) return holdSec
    long left = holdSec - (nowMs - quietSinceMs).intdiv(1000L)
    return (int) Math.max(1L, Math.min((long) holdSec, left))
}

// The off-hold timers are lost by unschedule() in updated() and by a reboot, and only a sensor
// event arms them again. Re-arm one for each policy that is on while its condition says off,
// so the virtual switch does not stay on until someone walks in.
private void rearmOffHolds() {
    Map snap = snapshot()
    POLICIES.each { Map p ->
        Boolean wantOn = (Boolean) this."${p.onMethod}"(snap)
        if (wantOn == null || wantOn) return
        if (syncDecision(p.key).decision != "on") return
        Integer holdSec = (settings."policy_${p.key}_holdSec" ?: p.defaultHoldSec) as Integer
        Integer inSec = remainingHoldSec(holdSec, state.tQuietSince as Long, now())
        logSched "policy ${p.key}: on with sensors quiet — off-check in ${inSec}s"
        runIn(inSec, p.offHandler as String)
    }
}

private String childDni(String key) { "${app.id}-bls-${key}" }
private String childLabel(String key) { "${app.label} ${key}" }

private void ensurePolicyChildren() {
    POLICIES.each { Map p ->
        String dni = childDni(p.key)
        if (getChildDevice(dni) == null) {
            addChildDevice("hubitat", "Virtual Switch", dni,
                [name: childLabel(p.key), label: childLabel(p.key), isComponent: true])
            logCfg "created child ${childLabel(p.key)} (${dni})"
        }
    }
}

private Map emptyScores() {
    return [
        correctOn: 0, missedOn: 0, falseOn: 0,
        prematureOff: 0, correctOff_quietConfirmed: 0, correctOff_anticipatedUser: 0,
        overHold: 0,
        latencyMsSum: 0L, latencySamples: 0
    ]
}

// state.policyState and state.scores hold one nested map per policy. Callers mutate a
// copy and write it back here, so the top-level key is always reassigned (see
// ARCHITECTURE.md, Platform constraints). Transitions are copied too: the resolver
// marks them resolved in place.
private Map policyStateOf(String key) {
    Map ps = ((state.policyState ?: [:]) as Map)[key] as Map
    if (ps == null) return null
    Map copy = new LinkedHashMap(ps)
    if (ps.transitions != null) copy.transitions = (ps.transitions as List).collect { new LinkedHashMap(it as Map) }
    return copy
}

private void putPolicyState(String key, Map ps) {
    Map all = new LinkedHashMap((state.policyState ?: [:]) as Map)
    all[key] = ps
    state.policyState = all
}

private Map scoresOf(String key) {
    Map s = ((state.scores ?: [:]) as Map)[key] as Map
    return s == null ? null : new LinkedHashMap(s)
}

private void putScores(String key, Map s) {
    Map all = new LinkedHashMap((state.scores ?: [:]) as Map)
    all[key] = s
    state.scores = all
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

private void checkScoringSchema() {
    if (state.scoringSchemaVersion != SCORING_SCHEMA_VERSION) {
        logCfg "scoring schema ${state.scoringSchemaVersion} -> ${SCORING_SCHEMA_VERSION} — resetting scores"
        state.scores = [:]
        state.scoringSchemaVersion = SCORING_SCHEMA_VERSION
    }
}

void sensorHandler(evt) {
    checkVersion()
    Map sensorState = new LinkedHashMap((state.sensorState ?: [:]) as Map)
    sensorState[evt.device.id as String] = [name: evt.name, value: evt.value, ts: now()]
    state.sensorState = sensorState
    recordEvent("sensor", evt.device.displayName, "${evt.name}=${evt.value}")
    refreshDerivedTimestamps()
    evaluatePolicies()
}

void wallSwitchHandler(evt) {
    checkVersion()
    recordEvent("wallSwitch", evt.device.displayName, evt.value)

    Long lastAct = state.tLastActivity as Long
    Long thresholdMs = ((settings.tManualOverride ?: 60) as Long) * 1000L
    if (lastAct == null || (now() - lastAct) > thresholdMs) {
        recordEvent("manualOverride", evt.device.displayName, "wallSwitch=${evt.value} (no recent sensor activity)")
        logInfo "manualOverride: wallSwitch ${evt.value} with no sensor activity in last ${thresholdMs}ms"
    }

    if (evt.value == "on") {
        scoreOn(now())
    } else if (evt.value == "off") {
        Long tQuietSince = state.tQuietSince as Long
        Long tForgotMs = ((settings.tForgot ?: 600) as Long) * 1000L
        if (tQuietSince != null && (now() - tQuietSince) >= tForgotMs) {
            Map forgot = new LinkedHashMap((state.userForgotOff ?: [count: 0, lapseSecSum: 0L]) as Map)
            Long lapseSec = (now() - tQuietSince).intdiv(1000L) as Long
            forgot.count = (forgot.count ?: 0) + 1
            forgot.lapseSecSum = (forgot.lapseSecSum ?: 0L) + lapseSec
            state.userForgotOff = forgot
            logInfo "userForgotOff: count=${forgot.count} lapseSec=${lapseSec}"
        }
    }
}

private void scoreOn(Long wallOnTs) {
    Long windowMs = (settings.wOn ?: 60) * 1000L
    POLICIES.each { Map p ->
        Map ps = syncDecision(p.key)
        // "Caught the user" = lights would have been on when they arrived.
        // Two ways that's true: (a) policy already ON at wall-on time;
        // (b) policy transitioned ON within wOn seconds before OR after
        // the wall-on (slight slack for sensor-fires-just-after-wall).
        boolean isOn = (ps.decision == "on")
        Map matchOn = ps.transitions?.reverse()?.find {
            it.edge == "on" && Math.abs((it.ts as Long) - wallOnTs) <= windowMs
        }
        Map lastOn = ps.transitions?.reverse()?.find { it.edge == "on" }
        Map s = scoresOf(p.key)
        if (isOn || matchOn != null) {
            s.correctOn = (s.correctOn ?: 0) + 1
            // If the resolver already classified this ON cycle as falseOn,
            // undo it — the wall came later, so this cycle was a catch.
            if (isOn && ps.lastOnClass == "falseOn") {
                s.falseOn = Math.max(0, (s.falseOn ?: 0) - 1)
            }
            // Latency uses the in-window transition when present, else the
            // most recent ON transition (older than wOn but still this cycle).
            Map ref = matchOn ?: lastOn
            if (ref != null) {
                Long lat = (ref.ts as Long) - wallOnTs
                s.latencyMsSum = (s.latencyMsSum ?: 0L) + lat
                s.latencySamples = (s.latencySamples ?: 0) + 1
            }
            ps.lastOnClass = "correctOn"
            putPolicyState(p.key, ps)
        } else {
            s.missedOn = (s.missedOn ?: 0) + 1
        }
        putScores(p.key, s)
    }
    logInfo "scoreOn: tallies updated; per-policy: ${state.scores.collectEntries { k, v -> [k, [correctOn: v.correctOn, missedOn: v.missedOn]] }}"
}

// Returns the policy's state after syncing it to its child switch.
private Map syncDecision(String key) {
    Map ps = policyStateOf(key)
    ChildDeviceWrapper child = getChildDevice(childDni(key))
    String swState = child?.currentValue("switch")
    if (swState != null && swState != ps.decision) {
        ps.decision = swState
        putPolicyState(key, ps)
    }
    return ps
}

void doorHandler(evt) {
    checkVersion()
    recordEvent("door", evt.device.displayName, evt.value)
}

void hfcHandler(evt) {
    checkVersion()
    Map sensorState = new LinkedHashMap((state.sensorState ?: [:]) as Map)
    sensorState["hfc"] = [value: evt.value, ts: now()]
    state.sensorState = sensorState
    recordEvent("hfc", evt.device.displayName, evt.value)
    evaluatePolicies()
}

private void recordEvent(String source, String device, String detail) {
    state.recent = ((state.recent ?: []) + [[ts: now(), source: source, device: device, detail: detail]]).takeRight(100)
}

private Map snapshot() {
    [
        hueMotion:     hueMotion?.currentValue("motion"),
        fp300Motion:   fp300Motion?.currentValue("motion"),
        fp300Presence: fp300Presence?.currentValue("motion"),
        wallSwitch:    wallSwitch?.currentValue("switch"),
        doorContact:   doorContact?.currentValue("contact"),
        hfcActive:     hfcActive?.currentValue("switch"),
    ]
}

Boolean policyHueOnly(Map snap) {
    return snap.hueMotion == "active"
}

Boolean policyFp300Hybrid(Map snap) {
    return snap.fp300Motion == "active" || snap.fp300Presence == "active"
}

Boolean policyFp300Mm(Map snap) {
    return snap.fp300Presence == "active"
}

Boolean policyAnyMotion(Map snap) {
    return snap.hueMotion == "active" || snap.fp300Motion == "active" || snap.fp300Presence == "active"
}

Boolean policyComposite(Map snap) {
    boolean anyActive = (snap.hueMotion == "active" || snap.fp300Motion == "active" || snap.fp300Presence == "active")
    if (anyActive) return true
    if (snap.hfcActive == "on") return true
    return false
}

private void evaluatePolicies() {
    Map snap = snapshot()
    POLICIES.each { Map p ->
        // Don't use `as Boolean` — it coerces null to false and breaks the abstain contract.
        Boolean wantOn = (Boolean) this."${p.onMethod}"(snap)
        Map ps = syncDecision(p.key)
        String current = ps.decision
        if (wantOn == null) return  // abstain
        if (wantOn && current == "off") {
            drivePolicy(p.key, "on")
        } else if (!wantOn && current == "on") {
            // Same-handler-name reschedule auto-cancels the previous runIn.
            Integer holdSec = (settings."policy_${p.key}_holdSec" ?: p.defaultHoldSec) as Integer
            runIn(holdSec, p.offHandler as String)
        }
    }
}

private void drivePolicy(String key, String edge) {
    ChildDeviceWrapper child = getChildDevice(childDni(key))
    if (child == null) return
    if (edge == "on") child.on() else child.off()
    Map ps = policyStateOf(key)
    String prev = ps.decision
    ps.decision = edge
    ps.lastTransitionTs = now()
    ps.transitions = ((ps.transitions ?: []) + [[ts: now(), edge: edge]]).takeRight(50)
    if (edge == "on") ps.lastOnClass = null  // pending — resolver or scoreOn will set it
    // Written before classifyOff, which reads and updates this policy's state itself.
    putPolicyState(key, ps)
    logCmd "policy ${key} -> ${edge}"
    if (edge == "off" && prev == "on") {
        classifyOff(key, now() as Long)
    } else if (edge == "on") {
        // Resolve this ON when its window closes, even if the resolver's self-rescheduling
        // chain was lost (nothing restarts it short of updated()).
        runIn(((settings.wOn ?: 60) as Integer) + 1, "resolveUnresolvedOns")
    }
}

// NOTE: prematureOff is unreachable for all currently-defined policies because each policy's
// on-condition is sensor-driven; the off-check re-evaluates and stays ON if sensors are still firing.
// The counter exists to catch future policies (e.g., time-of-day) that might decide OFF
// without consulting presence.
private void classifyOff(String key, Long tOff) {
    Map ps = policyStateOf(key)
    if (ps.lastOnClass == "falseOn") return  // bookkeeping-only — don't score

    Long tQuietMs = (settings.tQuiet ?: 60) * 1000L
    Long lastAct = state.tLastActivity as Long
    boolean prematureCondition = lastAct != null && (tOff - lastAct) < tQuietMs

    Map s = scoresOf(key)
    String offClass
    if (prematureCondition) {
        s.prematureOff = (s.prematureOff ?: 0) + 1
        offClass = "prematureOff"
    } else {
        String wallState = wallSwitch?.currentValue("switch")
        if (wallState == "off") {
            s.correctOff_quietConfirmed = (s.correctOff_quietConfirmed ?: 0) + 1
            offClass = "correctOff_quietConfirmed"
        } else {
            s.correctOff_anticipatedUser = (s.correctOff_anticipatedUser ?: 0) + 1
            offClass = "correctOff_anticipatedUser"
        }
    }
    ps.lastOffClass = offClass
    putScores(key, s)
    putPolicyState(key, ps)
    logInfo "classifyOff ${key} class=${offClass}"
}

void offCheckHueOnly()     { checkVersion(); reevaluateOff("hueOnly") }
void offCheckFp300Hybrid() { checkVersion(); reevaluateOff("fp300Hybrid") }
void offCheckFp300Mm()     { checkVersion(); reevaluateOff("fp300Mm") }
void offCheckAnyMotion()   { checkVersion(); reevaluateOff("anyMotion") }
void offCheckComposite()   { checkVersion(); reevaluateOff("composite") }

private void reevaluateOff(String key) {
    Map p = POLICIES.find { it.key == key }
    Map snap = snapshot()
    Boolean wantOn = (Boolean) this."${p.onMethod}"(snap)
    if (wantOn == null) return
    Map ps = policyStateOf(key)
    if (!wantOn && ps.decision == "on") {
        drivePolicy(key, "off")
    } else if (wantOn && ps.decision == "on") {
        logSched "policy ${key}: off-check fired but policy still wants ON"
    }
}

private boolean anyPresenceActive() {
    return (hueMotion?.currentValue("motion") == "active") ||
           (fp300Motion?.currentValue("motion") == "active") ||
           (fp300Presence?.currentValue("motion") == "active")
}

private void refreshDerivedTimestamps() {
    if (anyPresenceActive()) {
        state.tLastActivity = now()
        state.tQuietSince = null
    } else if (state.tQuietSince == null) {
        state.tQuietSince = now()
    }
}

void resolveUnresolvedOns() {
    checkVersion()
    Long windowMs = (settings.wOn ?: 60) * 1000L
    Long cutoff = now() - windowMs
    int processed = 0
    POLICIES.each { Map p ->
        if (processed >= RESOLVER_MAX_PER_TICK) return
        Map ps = policyStateOf(p.key)
        Map s = scoresOf(p.key)
        boolean falseOnChanged = false
        ps.transitions?.each { Map t ->
            if (processed >= RESOLVER_MAX_PER_TICK) return
            if (t.edge != "on") return
            if ((t.ts as Long) > cutoff) return  // window not yet closed
            if (t.resolved == true) return
            if (ps.lastOnClass != "correctOn" || ps.lastTransitionTs != t.ts) {
                s.falseOn = (s.falseOn ?: 0) + 1
                if (ps.decision == "on" && ps.lastTransitionTs == t.ts) {
                    ps.lastOnClass = "falseOn"
                }
                falseOnChanged = true
            }
            t.resolved = true
            processed++
        }
        if (falseOnChanged) {
            logInfo "falseOn classified for policy ${p.key} (count=${s.falseOn})"
        }

        // overHold: policy is ON, wall switch is OFF, room has been quiet > holdSec.
        // Latch via overHoldFlagged so we only count once per ON-cycle.
        if (ps.decision == "on") {
            String wallState = wallSwitch?.currentValue("switch")
            Long tQuietSince = state.tQuietSince as Long
            if (wallState == "off" && tQuietSince != null) {
                Integer holdSec = (settings."policy_${p.key}_holdSec" ?: p.defaultHoldSec) as Integer
                if ((now() - tQuietSince) > (holdSec * 1000L)) {
                    if (ps.overHoldFlagged != true) {
                        s.overHold = (s.overHold ?: 0) + 1
                        ps.overHoldFlagged = true
                        logInfo "overHold classified for policy ${p.key} (count=${s.overHold})"
                    }
                }
            }
        } else {
            ps.overHoldFlagged = false
        }
        if (s != null) putScores(p.key, s)
        putPolicyState(p.key, ps)
    }
    runIn((settings.wOn ?: 60) as Integer, "resolveUnresolvedOns")
}

private String buildScoreTable() {
    Long count = (state.userForgotOff?.count ?: 0) as Long
    Long avgLapse = count > 0 ? Math.round((state.userForgotOff.lapseSecSum / count) / 60.0) : 0
    StringBuilder sb = new StringBuilder()

    sb << "<p><b>userForgotOff:</b> count=${count}, avgLapseMin=${avgLapse}</p>"
    sb << "<table border='1' cellpadding='4' style='border-collapse:collapse;'>"
    sb << "<tr><th>policy</th><th>correctOn</th><th style='background:color-mix(in srgb, var(--hubitat-validation-color, #d32f2f) 15%, transparent)'>missedOn</th><th>falseOn</th>"
    sb << "<th style='background:color-mix(in srgb, var(--hubitat-validation-color, #d32f2f) 15%, transparent)'>prematureOff</th><th>correctOff_qC</th><th style='background:color-mix(in srgb, var(--hubitat-success-color, #356700) 15%, transparent)'>correctOff_aU</th>"
    sb << "<th>overHold</th><th>avgLatencyMs</th></tr>"
    POLICIES.each { Map p ->
        if (state.scores == null) return
        Map s = state.scores[p.key]
        if (s == null) return
        Long avgLat = s.latencySamples > 0 ? Math.round(s.latencyMsSum / s.latencySamples) : 0L
        sb << "<tr><td>${p.label}</td><td>${s.correctOn}</td><td style='background:color-mix(in srgb, var(--hubitat-validation-color, #d32f2f) 15%, transparent)'>${s.missedOn}</td><td>${s.falseOn}</td>"
        sb << "<td style='background:color-mix(in srgb, var(--hubitat-validation-color, #d32f2f) 15%, transparent)'>${s.prematureOff}</td><td>${s.correctOff_quietConfirmed}</td><td style='background:color-mix(in srgb, var(--hubitat-success-color, #356700) 15%, transparent)'>${s.correctOff_anticipatedUser}</td>"
        sb << "<td>${s.overHold}</td><td>${avgLat}</td></tr>"
    }
    sb << "</table>"
    Long since = state.observingSince as Long
    if (since != null) {
        sb << "<p><i>Observing since ${new Date(since)}</i></p>"
    }
    return sb.toString()
}

// Labels and driver values reach the admin page as HTML; escape them before they are interpolated.
private static String escapeHtml(Object v) {
    return (v == null ? "" : v.toString()).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace('"', "&quot;").replace("'", "&#39;")
}

private String buildRecentTable() {
    StringBuilder sb = new StringBuilder()
    sb << "<table border='1' cellpadding='4' style='border-collapse:collapse;'>"
    sb << "<tr><th>ts</th><th>source</th><th>device</th><th>detail</th></tr>"
    (state.recent ?: []).reverse().each { Map e ->
        sb << "<tr><td>${new Date(e.ts as Long)}</td><td>${escapeHtml(e.source)}</td><td>${escapeHtml(e.device)}</td><td>${escapeHtml(e.detail)}</td></tr>"
    }
    sb << "</table>"
    return sb.toString()
}

void appButtonHandler(String btn) {
    checkVersion()
    if (btn == "btnReset") {
        logInfo "reset counters"
        Map scores = new LinkedHashMap((state.scores ?: [:]) as Map)
        POLICIES.each { Map p -> scores[p.key] = emptyScores() }
        state.scores = scores
        state.userForgotOff = [count: 0, lapseSecSum: 0L]
        state.observingSince = now()
    }
}

void logsOff() {
    checkVersion()
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

// ── Logging (app) ─────────────────────────────────────────────────────
//   ⬇️ Evt  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${app.getLabel()}: " }

void logEvt  (String m) { if (debugEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${app.getLabel()}: ${m}" }
void logDebug(String m) { if (debugEnable) log.debug "${app.getLabel()}: ${m}" }
