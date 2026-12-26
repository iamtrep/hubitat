// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 *  Third Reality Water Leak Sensor (3RWS18BZ) Device Driver for Hubitat Elevation
 *
 *  Battery-powered IAS Zone sensor with a built-in siren.
 *
 *  ZCL clusters (endpoint 01):
 *    0x0001  Power Configuration (battery voltage and percentage)
 *    0x0006  On/Off: the siren
 *    0x0500  IAS Zone: zone status bit 0 is water
 *    0xFF01  Third Reality proprietary (mfg code 0x1233), firmware 1.00.66 and later:
 *            0x0010 siren enabled (1) or disabled (0), 0x0011 siren minutes (0 = no limit)
 *
 *  The sensor sends its zone status at every check-in, wet or dry: every 2 to 60 minutes depending
 *  on firmware, with no known setting for it. Each one is passed to sendEvent, so the device's last
 *  activity follows the check-ins while the hub stores an event only when the value changes.
 *
 *  The sensor sleeps, so whatever has to reach it goes out right after one of its own messages, and
 *  again after later ones until it answers (sendDue).
 *
 *  Not singleThreaded: parse() runs can overlap and lose each other's state writes, and nothing here
 *  depends on one surviving. Water never goes through state, and what is due to the siren is worked
 *  out from the settings and the values last read, so a lost write costs one repeated message.
 */

import groovy.transform.CompileStatic
import groovy.transform.Field
import hubitat.device.HubMultiAction
import hubitat.device.Protocol
import hubitat.zigbee.clusters.iaszone.ZoneStatus
import hubitat.zigbee.zcl.DataType

@Field static final String CODE_VERSION = "0.0.3"

@Field static final int CLUSTER_SIREN = 0xFF01
@Field static final Map MFG = [mfgCode: "0x1233"]
@Field static final int ATTR_SIREN_ENABLED = 0x0010
@Field static final int ATTR_SIREN_MINUTES = 0x0011

// cluster/attribute: zone state, zone status, battery percentage and voltage, siren settings
@Field static final List<String> REFRESH_READS = ["0500/0000", "0500/0002", "0001/0021", "0001/0020", "FF01/0010", "FF01/0011"]

@Field static final int MAX_TRIES = 3               // sends of one thing with no answer before giving up
@Field static final long REPLY_WAIT_MS = 10000L     // time the sensor has to answer before a resend
@Field static final int COMMAND_SPACING_MS = 333
@Field static final int SIREN_TEST_S = 5
@Field static final int OFFLINE_AFTER_S = 3 * 3600  // three check-ins at the slowest interval seen, 60 min

metadata {
    definition(
        name: "Third Reality Water Leak Sensor (3RWS18BZ)",
        namespace: "iamtrep",
        author: "pj",
        description: "Zigbee water leak sensor with battery level and siren settings",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/drivers/thirdreality/ThirdReality_3RWS18BZ.groovy"
    ) {
        capability "Battery"
        capability "Configuration"
        capability "Refresh"
        capability "Sensor"
        capability "WaterSensor"

        attribute "batteryVoltage", "number"
        attribute "healthStatus", "enum", ["online", "offline"]   // only with the healthCheck setting

        command "testSiren", [[name: "Sounds the siren for ${SIREN_TEST_S} seconds. Press the sensor's button first to wake it."]]
        command "stopSiren", [[name: "Silences the siren, during a leak too"]]

        fingerprint profileId: "0104", endpointId: "01", inClusters: "0000,FF01,FF00,0001,0500", outClusters: "0019,0006",
            model: "3RWS18BZ", manufacturer: "Third Reality, Inc", controllerType: "ZGB"
        fingerprint profileId: "0104", endpointId: "01", inClusters: "0000,FF01,FF00,0003,0001,0500,0006", outClusters: "0019,0006",
            model: "3RWS18BZ", manufacturer: "Third Reality, Inc", controllerType: "ZGB"
        fingerprint profileId: "0104", endpointId: "01", inClusters: "0000,0001,0500", outClusters: "0019,0006",
            model: "3RWS18BZ", manufacturer: "Third Reality, Inc", controllerType: "ZGB"
    }

    preferences {
        // An enum, not a bool: a bool with no value yet would be saved as off and mute the siren
        input name: "sirenEnabled", type: "enum", title: "<b>Siren</b>", options: ["on": "Sounds on a leak", "off": "Silent"],
            description: "Filled in from the sensor. A change reaches it at its next check-in, or when its button is pressed. Firmware 1.00.66 or later."
        input name: "sirenMinutes", type: "number", title: "<b>Siren duration (minutes)</b>", range: "0..255",
            description: "1 to 255, or 0 to sound until dry. Filled in from the sensor."
        input name: "healthCheck", type: "bool", title: "<b>Report health status</b>", defaultValue: false,
            description: "Sets healthStatus to offline after 3 hours without a check-in, and back to online at the next message."
        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false
        input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
    }
}

// ── Lifecycle and commands ───────────────────────────────────────────

void installed() {
    logDebug "installed()"
    configure()
}

// The siren settings are compared with the sensor's own at each message, so saving needs no send
void updated() {
    logDebug "updated()"
    state.remove("tries")
    unschedule("logsOff")
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
    setUpHealthCheck()
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    // left by other leak sensor drivers; nothing would update them again
    ["healthStatus", "powerSource", "rtt", "checkInterval", "presence"].each { device.deleteCurrentState(it) }
    configure()
}

// The hub calls this when the sensor pairs, awake, so it sends at once
void configure() {
    logCfg "configuring"
    state.codeVersion = CODE_VERSION
    state.remove("tries")
    state.enrollDue = true
    state.readsDue = REFRESH_READS
    setUpHealthCheck()
    sendDue(true)
}

void refresh() {
    logDebug "refresh(): the reads go out after the sensor's next message"
    forgetTries("reads")
    state.readsDue = REFRESH_READS
}

void testSiren() {
    if (device.currentValue("water") == "wet") {
        logWarn "siren test refused: the sensor is wet"
        return
    }
    logCmd "siren test"
    // recorded first: if the off command or the job below is lost, the next message sends it
    state.sirenOff = [after: now() + SIREN_TEST_S * 1000L]
    forgetTries("sirenOff")
    runIn(SIREN_TEST_S, "endSirenTest")
    sendZigbeeCommands(zigbee.command(0x0006, 0x01))
}

void endSirenTest() {
    if (device.currentValue("water") == "wet") return
    state.sirenOff = [after: 0L]    // again: a message parsed during testSiren() can have undone its state
    sendDue(true)
}

void stopSiren() {
    logCmd "siren off"
    state.sirenOff = [after: 0L]
    forgetTries("sirenOff")
    sendDue(true)
}

// ── Health status (opt-in) ───────────────────────────────────────────

private void setUpHealthCheck() {
    unschedule("checkHealth")
    if (healthCheck) runEvery1Hour("checkHealth")
    else device.deleteCurrentState("healthStatus")
}

// Nothing is sent to the sensor. A hub up for less than the limit may have missed the check-ins
// itself, so it does not judge yet.
void checkHealth() {
    // Offline is sent once: any event, a repeat too, moves last activity, and an inactivity rule
    // would then never see a dead sensor as silent
    if (device.currentValue("healthStatus") == "offline" || location.hub.uptime < OFFLINE_AFTER_S) return
    Date last = device.getLastActivity()
    if (last == null || now() - last.time < OFFLINE_AFTER_S * 1000L) return
    logWarn "offline: nothing received since ${last.format('yyyy-MM-dd HH:mm', location.timeZone)}"
    sendEvent(name: "healthStatus", value: "offline", descriptionText: "${device.displayName} is offline")
}

// ── Sending to a sleeping sensor ─────────────────────────────────────

// Sends what the sensor has not confirmed yet. Called after each of its messages; the wait keeps
// its answers from setting off a resend.
private void sendDue(boolean force = false) {
    if (!force && state.sentAt != null && now() - (state.sentAt as long) < REPLY_WAIT_MS) return
    List<String> cmds = sirenOffCommands() + enrollCommands() + sirenSettingCommands() + readCommands()
    if (cmds.empty) return
    state.sentAt = now()
    sendZigbeeCommands(cmds)
}

private List<String> sirenOffCommands() {
    Map due = state.sirenOff as Map
    if (!due || now() < (due.after as long)) return []
    if (!tryAgain("sirenOff", "siren off")) {
        state.remove("sirenOff")
        return []
    }
    return zigbee.command(0x0006, 0x00) + zigbee.readAttribute(0x0006, 0x0000)
}

// Writes the hub's address to the sensor and enrolls it. Firmware 1.00.66 may never enroll; it
// reports leaks all the same.
private List<String> enrollCommands() {
    if (!state.enrollDue) return []
    if (!tryAgain("enroll", "enrollment (leaks are reported without it)")) {
        state.remove("enrollDue")
        return []
    }
    List<String> cmds = ["zdo bind 0x${device.deviceNetworkId} 0x01 0x01 0x0001 {${device.zigbeeId}} {}".toString()]
    cmds += zigbee.enrollResponse()
    if (!(state.readsDue as List)?.contains("0500/0000")) cmds += zigbee.readAttribute(0x0500, 0x0000)
    return cmds
}

private List<String> sirenSettingCommands() {
    return sirenSettingCommand(ATTR_SIREN_ENABLED, wantedSirenEnabled(), state.sirenEnabled as Integer, "siren setting") +
        sirenSettingCommand(ATTR_SIREN_MINUTES, wantedSirenMinutes(), state.sirenMinutes as Integer, "siren duration")
}

// A setting never filled in leaves the sensor as it is. The wanted value is part of the key, so a
// new choice gets its own tries.
private List<String> sirenSettingCommand(int attr, Integer wanted, Integer actual, String what) {
    if (wanted == null || wanted == actual) return []
    if (!tryAgain("${attr}=${wanted}", "${what} ${wanted}")) return []
    return zigbee.writeAttribute(CLUSTER_SIREN, attr, DataType.UINT8, wanted, MFG) + zigbee.readAttribute(CLUSTER_SIREN, attr, MFG)
}

private Integer wantedSirenEnabled() {
    return sirenEnabled == null ? null : (sirenEnabled == "off" ? 0 : 1)
}

private Integer wantedSirenMinutes() {
    return sirenMinutes == null ? null : Math.max(0, Math.min(255, sirenMinutes as int))
}

private List<String> readCommands() {
    List<String> due = (state.readsDue ?: []) as List<String>
    if (due.empty) return []
    if (!tryAgain("reads", "reads ${due}")) {
        state.remove("readsDue")
        return []
    }
    return due.collectMany { String key ->
        List<Integer> ids = key.tokenize("/").collect { Integer.parseInt(it, 16) }
        ids[0] == CLUSTER_SIREN ? zigbee.readAttribute(ids[0], ids[1], MFG) : zigbee.readAttribute(ids[0], ids[1])
    }
}

// Counts a send; false once MAX_TRIES sends had no answer, with one warning
private boolean tryAgain(String key, String what) {
    Map tries = (state.tries ?: [:]) as Map
    int sent = (tries[key] ?: 0) as int
    if (sent > MAX_TRIES) return false
    state.tries = tries + [(key): sent + 1]
    if (sent < MAX_TRIES) return true
    logWarn "the sensor did not confirm ${what} after ${MAX_TRIES} tries; Configure starts over"
    return false
}

private void forgetTries(String key) {
    Map tries = (state.tries ?: [:]) as Map
    if (tries.containsKey(key)) state.tries = tries.findAll { it.key != key }
}

private void sendZigbeeCommands(List<String> cmds) {
    List<String> send = delayBetween(cmds.findAll { !it.startsWith("delay") }, COMMAND_SPACING_MS)
    logTrace "sending ${send}"
    sendHubCommand(new HubMultiAction(send, Protocol.ZIGBEE))
}

// ── Parsing ──────────────────────────────────────────────────────────

void parse(String description) {
    logTrace "parsing ${description}"
    // Water first: nothing else may delay or break it
    if (description?.startsWith("zone status") || description?.startsWith("zone report")) {
        ZoneStatus zone = zigbee.parseZoneStatus(description)
        handleWater(zone.isAlarm1Set())
    } else if (description?.startsWith("enroll request")) {
        logRx "enroll request"
        // Only the answer: enrollResponse() would write the hub's address again each time
        sendZigbeeCommands(zigbee.enrollResponse().findAll { it.startsWith("he raw") })
    } else {
        parseMessage(zigbee.parseDescriptionAsMap(description))
    }

    if (healthCheck) sendEvent(name: "healthStatus", value: "online", descriptionText: "${device.displayName} is online")

    if (state.codeVersion != CODE_VERSION) {
        logVer "new version: ${CODE_VERSION} (was: ${state.codeVersion})"
        state.codeVersion = CODE_VERSION
        state.readsDue = REFRESH_READS
    }
    sendDue()
}

private void parseMessage(Map descMap) {
    if (descMap.attrId != null) {
        parseAttributeReport(descMap)
        descMap.additionalAttrs?.each { Map add -> parseAttributeReport(add + [cluster: descMap.cluster]) }
    } else if (descMap.profileId == "0000") {
        logTrace "unhandled ZDO message: cluster=${descMap.clusterId} data=${descMap.data}"
    } else {
        logTrace "unhandled message: cluster=${descMap.clusterId} command=${descMap.command} data=${descMap.data}"
    }
}

private void parseAttributeReport(Map descMap) {
    if (descMap.value == null) {
        logDebug "no value for ${descMap.cluster}/${descMap.attrId}"
        return
    }
    String key = "${descMap.cluster}/${descMap.attrId}"
    // Before the conversion: other attributes can hold text (firmware 1.00.80 reports 0000/0010 as "undefined")
    if (!REFRESH_READS.contains(key) && key != "0006/0000") {
        logTrace "unhandled attribute ${key} value ${descMap.value}"
        return
    }
    int raw = Integer.parseInt(descMap.value as String, 16)
    markRead(key)

    switch (key) {
        case "0500/0000":
            state.enrolled = raw == 1
            if (raw == 1) {
                state.remove("enrollDue")
                forgetTries("enroll")
            }
            break
        case "0500/0002":
            handleWater((raw & 0x0001) != 0)
            break
        case "0001/0021":
            if (raw != 0xFF) sendReading("battery", batteryPercent(raw), "%")
            break
        case "0001/0020":
            if (raw != 0 && raw != 0xFF) sendReading("batteryVoltage", raw / 10.0, "V")
            break
        case "0006/0000":
            handleSirenState(raw != 0)
            break
        case "FF01/0010":
            state.sirenEnabled = raw
            if (sirenEnabled == null) device.updateSetting("sirenEnabled", [value: raw ? "on" : "off", type: "enum"])
            confirmSetting(ATTR_SIREN_ENABLED, raw, wantedSirenEnabled(), "siren is ${raw ? 'enabled' : 'disabled'}")
            break
        case "FF01/0011":
            state.sirenMinutes = raw
            if (sirenMinutes == null) device.updateSetting("sirenMinutes", [value: raw, type: "number"])
            confirmSetting(ATTR_SIREN_MINUTES, raw, wantedSirenMinutes(), "siren duration is ${raw ? raw + ' min' : 'unlimited'}")
            break
    }
}

private void markRead(String key) {
    List<String> due = (state.readsDue ?: []) as List<String>
    if (!due.contains(key)) return
    due = due - key
    if (due.empty) {
        state.remove("readsDue")
        forgetTries("reads")
    } else {
        state.readsDue = due
    }
}

private void confirmSetting(int attr, int raw, Integer wanted, String text) {
    if (raw != wanted) return
    if ((state.tries as Map)?.containsKey("${attr}=${raw}".toString())) logCfg text
    forgetTries("${attr}=${raw}")
}

private void handleWater(boolean wet) {
    String value = wet ? "wet" : "dry"
    boolean changed = device.currentValue("water") != value
    if (!changed) logRx "check-in, ${value}"
    else if (wet) logWarn "water detected"
    else logInfo "is dry"
    sendEvent(name: "water", value: value, type: "physical", descriptionText: "${device.displayName} is ${value}")
    // An off not yet delivered, from a siren test or stopSiren, must not silence a leak that starts after it
    if (wet && changed) state.remove("sirenOff")
}

private void handleSirenState(boolean on) {
    logDebug "siren is ${on ? 'on' : 'off'}"
    Map due = state.sirenOff as Map
    if (on || !due || now() < (due.after as long)) return
    state.remove("sirenOff")
    forgetTries("sirenOff")
}

private void sendReading(String name, Object value, String unit) {
    String text = "${name == 'battery' ? 'battery' : 'battery voltage'} is ${value}${unit}"
    logInfo text
    sendEvent(name: name, value: value, unit: unit, type: "physical", descriptionText: "${device.displayName} ${text}")
}

// Half-percent steps. Firmware 1.00.23 and earlier sends whole percents and is not handled.
@CompileStatic
static int batteryPercent(int raw) {
    return Math.min(100, Math.round(raw / 2.0f))
}

void logsOff() {
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

// ── Logging ──────────────────────────────────────────────────────────
//   ⬇️ Rx  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  📦 Ota  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${device.displayName}: " }

void logRx   (String m) { if (debugEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }
void logOta  (String m) { if (txtEnable != false) log.info  logp('📦') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }
void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${device.displayName}: ${m}" }
void logDebug(String m) { if (debugEnable) log.debug "${device.displayName}: ${m}" }
