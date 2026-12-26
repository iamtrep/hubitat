// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 *  Third Reality Vibration Sensor (3RVS01031Z) Device Driver for Hubitat Elevation
 *
 *  Battery-powered IAS Zone sensor. Its sensitivity (four levels) and its beeper are set with the
 *  switches inside the case and cannot be read or changed over Zigbee.
 *
 *  ZCL clusters (endpoint 01):
 *    0x0001  Power Configuration (battery voltage and percentage), reported about every 5 hours
 *    0x0500  IAS Zone: zone status bit 0 is vibration
 *    0xFFF1  Third Reality proprietary, used WITHOUT a manufacturer code:
 *            0x0000 vibrating (1) or still (0), 0x0001-0x0003 X, Y and Z acceleration in mg (int16),
 *            0x0004 cool-down time in seconds (uint16, 0 to 7200)
 *
 *  Firmware 1.00.55, as captured on five sensors:
 *    - A change of state is sent as a zone status and repeated about 2, 10, 42 and 170 s later. The
 *      state is also sent every 10 minutes. A lost message is therefore made up for by the next one.
 *    - While vibrating it reports the flag and the three axes together about once a second, and
 *      nothing sets that rate. The zone status goes quiet after 170 s, so the flag is used as well.
 *    - It asks its parent for messages every 15 s, whatever else it does, and a parent keeps one for
 *      about 7 s: a single command gets through half the time. Commands are repeated to cover the
 *      whole 15 s (sendDue).
 *
 *  Not singleThreaded: parse() runs can overlap and lose each other's state writes. The state that
 *  counts is in the attributes and is sent again by the sensor; a lost write costs one repeated
 *  command, or a clear delay that ends early or starts over.
 */

import groovy.transform.CompileStatic
import groovy.transform.Field
import hubitat.device.HubMultiAction
import hubitat.device.Protocol
import hubitat.zigbee.zcl.DataType

@Field static final String CODE_VERSION = "0.0.2"

@Field static final int CLUSTER_VIBRATION = 0xFFF1
@Field static final int ATTR_COOL_DOWN = 0x0004
@Field static final int MAX_COOL_DOWN_S = 7200
@Field static final int MAX_CLEAR_DELAY_S = 3600

// What can be due to the sensor: attributes to read, as cluster/attribute, and these two
@Field static final String DUE_ENROLL = "enroll"
@Field static final String DUE_COOL_DOWN = "cool-down time"
@Field static final String READ_COOL_DOWN = "FFF1/0004"
// zone state, zone status, battery percentage and voltage, cool-down time (a @Field can't use another)
@Field static final List<String> REFRESH_READS = ["0500/0000", "0500/0002", "0001/0021", "0001/0020", "FFF1/0004"]

@Field static final int RESEND_S = 6                // under the 7 s a parent keeps a message
@Field static final int SENDS_PER_ROUND = 4         // 0, 6, 12 and 18 s: one whole 15 s poll interval
@Field static final int MAX_ROUNDS = 3              // a new round starts at one of the sensor's messages
@Field static final long ROUND_WAIT_MS = 10000L     // time for the answers to a round's last send
@Field static final int COMMAND_SPACING_MS = 333
@Field static final int OFFLINE_AFTER_S = 3600      // six check-ins

metadata {
    definition(
        name: "Third Reality Vibration Sensor (3RVS01031Z)",
        namespace: "iamtrep",
        author: "pj",
        description: "Zigbee vibration sensor with acceleration on three axes, battery level and a clear delay",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/drivers/thirdreality/ThirdReality_3RVS01031Z.groovy"
    ) {
        capability "AccelerationSensor"
        capability "Battery"
        capability "Configuration"
        capability "MotionSensor"       // follows acceleration, for apps that take only motion sensors
        capability "Refresh"
        capability "Sensor"
        capability "ThreeAxis"          // only with the axisReports setting

        attribute "batteryVoltage", "number"
        attribute "healthStatus", "enum", ["online", "offline"]   // only with the healthCheck setting

        fingerprint profileId: "0104", endpointId: "01", inClusters: "0000,0001,0500,FFF1", outClusters: "0019",
            model: "3RVS01031Z", manufacturer: "Third Reality, Inc", controllerType: "ZGB"
        fingerprint profileId: "0104", endpointId: "01", inClusters: "0000,0001,0500,FFF1,0006", outClusters: "0019",   // firmware after 1.00.55
            model: "3RVS01031Z", manufacturer: "Third Reality, Inc", controllerType: "ZGB"
    }

    preferences {
        input name: "clearDelay", type: "number", title: "<b>Clear delay (seconds)</b>", range: "0..${MAX_CLEAR_DELAY_S}", defaultValue: 0,
            description: "How long the sensor must stay still before it goes inactive. A running appliance stops and starts many times a minute; a delay joins that into one run, but it also makes one bump last that long: keep it under the time a rule waits for active. 0 follows the sensor."
        input name: "coolDown", type: "number", title: "<b>Cool-down time (seconds)</b>", range: "0..${MAX_COOL_DOWN_S}",
            description: "Kept in the sensor: how long it goes on reporting vibration after the last movement, on top of its own 3 seconds. It adds to the clear delay. Filled in from the sensor."
        input name: "axisReports", type: "bool", title: "<b>Report the three axes</b>", defaultValue: false,
            description: "Sends threeAxis in mg, about one event a second for as long as the sensor vibrates."
        input name: "healthCheck", type: "bool", title: "<b>Report health status</b>", defaultValue: false,
            description: "Sets healthStatus to offline after an hour without a message (the sensor sends one every 10 minutes), and back to online at the next one."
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

void updated() {
    logDebug "updated()"
    unschedule("logsOff")
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
    if (!axisReports) device.deleteCurrentState("threeAxis")
    setUpHealthCheck()
    if (coolDownDiffers()) addDue([DUE_COOL_DOWN])
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    // left by other drivers; nothing would update them again
    ["contact", "threeAxis", "healthStatus", "powerSource", "batteryStatus", "checkInterval", "presence"].each { device.deleteCurrentState(it) }
    configure()
}

void configure() {
    logCfg "configuring"
    state.codeVersion = CODE_VERSION
    setUpHealthCheck()
    // written even when it was confirmed before: this also runs at pairing, after which the sensor may have lost it
    addDue([DUE_ENROLL] + REFRESH_READS + (coolDown == null ? [] : [DUE_COOL_DOWN]))
}

void refresh() {
    logDebug "refresh()"
    addDue(REFRESH_READS)
}

// ── Health status (opt-in) ───────────────────────────────────────────

private void setUpHealthCheck() {
    unschedule("checkHealth")
    if (healthCheck) runEvery1Hour("checkHealth")
    else device.deleteCurrentState("healthStatus")
}

// Nothing is sent to the sensor. A hub up for less than the limit may have missed the messages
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

// ── Sending to the sensor ────────────────────────────────────────────

private void addDue(List<String> items) {
    state.due = (dueItems() + items).unique()
    state.sends = 0
    sendDue()
}

private List<String> dueItems() {
    return (state.due ?: []) as List<String>
}

// Sends everything not yet answered, and again every RESEND_S for one round. A sensor that answers
// nothing (a flat battery, or out of range) gets its next round only after it has sent something.
void sendDue() {
    List<String> due = dueItems()
    if (due.empty) return
    int sends = (state.sends ?: 0) as int
    if (sends >= MAX_ROUNDS * SENDS_PER_ROUND) {
        logWarn "no answer from the sensor for: ${due.join(', ')}. Configure tries again; if other messages arrive, check its batteries"
        state.remove("due")
        return
    }
    state.sends = sends + 1
    state.sentAt = now()
    if (state.sends % SENDS_PER_ROUND != 0) runIn(RESEND_S, "sendDue")
    sendZigbeeCommands(due.collectMany { commandsFor(it) })
}

private void sendNextRound() {
    // Not a count of sends: a round cut short by a restart or a lost state write goes on from here
    if (state.due && (state.sentAt == null || now() - (state.sentAt as long) >= ROUND_WAIT_MS)) sendDue()
}

private List<String> commandsFor(String item) {
    if (item == DUE_ENROLL) {
        return ["zdo bind 0x${device.deviceNetworkId} 0x01 0x01 0x0001 {${device.zigbeeId}} {}".toString()] + zigbee.enrollResponse()
    }
    if (item == DUE_COOL_DOWN) {
        Integer wanted = wantedCoolDown()
        if (wanted == null) return []
        return zigbee.writeAttribute(CLUSTER_VIBRATION, ATTR_COOL_DOWN, DataType.UINT16, wanted) +
            zigbee.readAttribute(CLUSTER_VIBRATION, ATTR_COOL_DOWN)
    }
    List<Integer> ids = item.tokenize("/").collect { Integer.parseInt(it, 16) }
    return zigbee.readAttribute(ids[0], ids[1])
}

private void answered(String item) {
    List<String> due = dueItems()
    if (due.contains(item)) state.due = due - item
}

// A setting never filled in leaves the sensor as it is
private Integer wantedCoolDown() {
    return coolDown == null ? null : Math.max(0, Math.min(MAX_COOL_DOWN_S, coolDown as int))
}

private boolean coolDownDiffers() {
    return coolDown != null && wantedCoolDown() != (state.coolDown as Integer)
}

private void sendZigbeeCommands(List<String> cmds) {
    List<String> send = delayBetween(cmds.findAll { !it.startsWith("delay") }, COMMAND_SPACING_MS)
    if (send.empty) return
    logTrace "sending ${send}"
    sendHubCommand(new HubMultiAction(send, Protocol.ZIGBEE))
}

// ── Parsing ──────────────────────────────────────────────────────────

void parse(String description) {
    logTrace "parsing ${description}"
    if (description?.startsWith("zone status") || description?.startsWith("zone report")) {
        handleVibration(zigbee.parseZoneStatus(description).isAlarm1Set())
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
        addDue(REFRESH_READS)
    } else {
        sendNextRound()
    }
}

private void parseMessage(Map descMap) {
    if (descMap.attrId != null) {
        List<Map> records = [descMap] + ((descMap.additionalAttrs ?: []) as List<Map>)
        Map<String, String> values = records.findAll { it.value != null }.collectEntries { [(it.attrId as String): it.value as String] }
        parseAttributes(descMap.cluster as String, values)
    } else if (descMap.command == "01" && !descMap.isClusterSpecific && descMap.data?.size() == 3) {
        handleRefusal("${descMap.clusterId}/${descMap.data[1]}${descMap.data[0]}")
    } else if (descMap.profileId == "0000") {
        logTrace "unhandled ZDO message: cluster=${descMap.clusterId} data=${descMap.data}"
    } else {
        logTrace "unhandled message: cluster=${descMap.clusterId} command=${descMap.command} data=${descMap.data}"
    }
}

// A read answered with an error status and no value; asking again would get the same
private void handleRefusal(String attribute) {
    logWarn "the sensor refused to read ${attribute}"
    answered(attribute)
    if (attribute == READ_COOL_DOWN) answered(DUE_COOL_DOWN)
}

private void parseAttributes(String cluster, Map<String, String> values) {
    switch (cluster) {
        case "0500":
            if (values["0000"] != null) {
                state.enrolled = hexToInt(values["0000"]) == 1
                answered(DUE_ENROLL)
            }
            if (values["0002"] != null) handleVibration((hexToInt(values["0002"]) & 0x0001) != 0)
            break
        case "0001":
            if (values["0021"] != null) handleBatteryPercent(hexToInt(values["0021"]))
            if (values["0020"] != null) handleBatteryVoltage(hexToInt(values["0020"]))
            break
        case "FFF1":
            if (values["0000"] != null) handleVibration(hexToInt(values["0000"]) != 0)
            if (axisReports && ["0001", "0002", "0003"].every { values[it] != null }) handleAxes(values)
            if (values["0004"] != null) handleCoolDown(hexToInt(values["0004"]))
            break
        default:
            logTrace "unhandled attributes on cluster ${cluster}: ${values}"
    }
    values.keySet().each { answered("${cluster}/${it}".toString()) }
}

// ── Vibration ────────────────────────────────────────────────────────

// Zone status and the flag on 0xFFF1 say the same thing a few ms apart, and either may be lost
private void handleVibration(boolean vibrating) {
    if (vibrating) {
        cancelClear()
        sendVibration(true)
    } else if (!clearDelay || device.currentValue("acceleration") != "active") {
        cancelClear()
        sendVibration(false)
    } else if (state.stillSince == null) {
        logDebug "still; inactive in ${clearDelay} s"
        state.stillSince = now()
        runIn(clearDelay as int, "endClearDelay")
    } else if (now() - (state.stillSince as long) >= (clearDelay as int) * 1000L) {
        endClearDelay()     // a restart dropped the job
    }
}

private void cancelClear() {
    if (state.stillSince == null) return
    state.remove("stillSince")
    unschedule("endClearDelay")
}

void endClearDelay() {
    if (state.stillSince == null) return    // vibrating again
    state.remove("stillSince")
    sendVibration(false)
}

private void sendVibration(boolean vibrating) {
    String acceleration = vibrating ? "active" : "inactive"
    String motion = vibrating ? "active" : "inactive"
    if (device.currentValue("acceleration") != acceleration) logInfo "vibration ${vibrating ? 'detected' : 'stopped'}"
    // Repeats too: the hub stores only changes, and each one moves the device's last activity
    sendEvent(name: "acceleration", value: acceleration, type: "physical", descriptionText: "${device.displayName} acceleration is ${acceleration}")
    sendEvent(name: "motion", value: motion, type: "physical", descriptionText: "${device.displayName} motion is ${motion}")
}

private void handleAxes(Map<String, String> values) {
    String axes = "[x:${signed16(values['0001'])},y:${signed16(values['0002'])},z:${signed16(values['0003'])}]"
    logRx "axes ${axes}"
    sendEvent(name: "threeAxis", value: axes, unit: "mg", type: "physical", descriptionText: "${device.displayName} axes are ${axes} mg")
}

private void handleCoolDown(int seconds) {
    boolean writing = dueItems().contains(DUE_COOL_DOWN)
    state.coolDown = seconds
    if (coolDown == null) device.updateSetting("coolDown", [value: seconds, type: "number"])
    if (!writing) return
    if (seconds == wantedCoolDown()) {
        answered(DUE_COOL_DOWN)
        logCfg "cool-down time is ${seconds} s"
    } else {
        logDebug "cool-down time is still ${seconds} s"
    }
}

// ── Battery ──────────────────────────────────────────────────────────

private void handleBatteryPercent(int raw) {
    if (raw != 0xFF) sendReading("battery", "battery", halfPercent(raw), "%")
}

private void handleBatteryVoltage(int raw) {
    if (raw != 0 && raw != 0xFF) sendReading("batteryVoltage", "battery voltage", raw / 10.0, "V")
}

private void sendReading(String name, String label, Object value, String unit) {
    String text = "${label} is ${value}${unit}"
    logInfo text
    sendEvent(name: name, value: value, unit: unit, type: "physical", descriptionText: "${device.displayName} ${text}")
}

// ── Conversions ──────────────────────────────────────────────────────

@CompileStatic
static int hexToInt(String hex) {
    return Integer.parseInt(hex, 16)
}

@CompileStatic
static int signed16(String hex) {
    return (int) (short) Integer.parseInt(hex, 16)
}

@CompileStatic
static int halfPercent(int raw) {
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
