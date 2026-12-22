/**
 *
 *  IKEA Window Blind driver for Hubitat Elevation
 *
 *  Originally inspired by a4refillpad's IKEA Window Blinds driver
 *  (Wayne Man, Apache-2.0):
 *    https://github.com/a4refillpad/hubitat-IKEA-window-blinds
 *
 *  Copyright (c) Wayne Man — original
 *  Copyright (c) 2025-2026 PJ — modifications and additions
 *  SPDX-License-Identifier: Apache-2.0
 *
 *	Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 *	in compliance with the License. You may obtain a copy of the License at:
 *
 *		http://www.apache.org/licenses/LICENSE-2.0
 *
 *	Unless required by applicable law or agreed to in writing, software distributed under the License is distributed
 *	on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License
 *	for the specific language governing permissions and limitations under the License.
 *
 */

import groovy.transform.CompileStatic
import groovy.transform.Field
import hubitat.zigbee.zcl.DataType
import com.hubitat.hub.domain.Event

@Field static final String CODE_VERSION = "0.1.2"

metadata {
    definition(
        name: "IKEA Window Blinds",
        namespace: "iamtrep",
        author: "pj",
        description: "Zigbee driver for IKEA window blinds",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/drivers/IKEA-Blinds.groovy"
    ) {
        capability "Actuator"
        capability "Battery"
        capability "Configuration"
        capability "Refresh"
	    capability "Switch"
	    capability "Switch Level"
        capability "Window Shade"

        command 'updateFirmware'

        fingerprint profileId:'0104', endpointId:'01', inClusters: "0000,0001,0003,0004,0005,0020,0102", outClusters: "0019",
            manufacturer: "IKEA of Sweden", model: "FYRTUR block-out roller blind", deviceJoinName: "IKEA FYRTUR Roller Blind E1757", controllerType:'ZGB'

        fingerprint profileId: "0104", inClusters: "0000,0001,0003,0004,0005,0020,0102", outClusters: "0019",
            manufacturer: "IKEA of Sweden", model: "KADRILJ roller blind", deviceJoinName: "IKEA KADRILJ Roller Blind E1926", controllerType:'ZGB'

        fingerprint profileId:'0104', endpointId:'01', inClusters: "0000,0001,0003,0004,0005,0020,0102,1000,FC7C", outClusters: "0019,1000",
            manufacturer: "IKEA of Sweden", model: "PRAKTLYSING cellular blind", deviceJoinName: "IKEA PRAKTLYSING Cellular Shade E2102", controllerType:'ZGB'

        fingerprint profileId:'0104', endpointId:'01', inClusters: "0000,0001,0003,0004,0005,0020,0102", outClusters: "0019",
            manufacturer: "IKEA of Sweden", model: "TREDANSEN block-out cellul blind", deviceJoinName: "IKEA TREDANSEN Cellular Shade E2103", controllerType:'ZGB'

    }

    preferences {
        input name: "openThreshold", type: "number", defaultValue: 97, range: "95..100", title: "Shade Open Threshold",
            description: "Threshold beyond which shade is considered open (%)"
        input name: "closedThreshold", type: "number", defaultValue: 3, range: "0..5", title: "Shade Closed Threshold",
            description: "Threshold beyond which shade is considered closed (%)"
        input name: "openMargin", type: "number", defaultValue: 0, range: "0..10", title: "Open Margin",
            description: "Stop this far short of fully retracted to spare the mechanism; still reported as 100% (%)"

        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging info", defaultValue: false, required: true, submitOnChange: true
        if (debugEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging info (for development purposes)", defaultValue: false
       }
    }

}

@Field static final Integer WINDOW_COVERING_CLUSTER = 0x0102
@Field static final Integer LIFT_POSITION_ATTR = 0x0008
@Field static final Integer CONFIG_STATUS_ATTR = 0x0007
@Field static final Integer WC_OPEN_COMMAND = 0x00
@Field static final Integer WC_CLOSE_COMMAND = 0x01
@Field static final Integer WC_STOP_COMMAND = 0x02
@Field static final Integer WC_SET_POSITION_COMMAND = 0x05

@Field static final Integer BASIC_CLUSTER = 0x0000
@Field static final Integer SW_BUILD_ID_ATTR = 0x4000
@Field static final Integer POWER_CONFIG_CLUSTER = 0x0001
@Field static final Integer BATTERY_PERCENTAGE_ATTR = 0x0021

// an upward move this driver did not send (the remote is bound to the blind) is caught in this
// last stretch of travel and redirected to the open margin
@Field static final Integer INTERCEPT_ZONE_PCT = 20
// a move target older than this is treated as lost (full travel takes well under a minute)
@Field static final Long TARGET_TTL_MS = 90000L

// capabilities

void configure() {
    logTrace "configure()"

    state.clear()
    state.lastTx = 0
    state.lastRx = 0
    state.codeVersion = CODE_VERSION

    List<String> cmds = []
    cmds += zigbee.configureReporting(POWER_CONFIG_CLUSTER, BATTERY_PERCENTAGE_ATTR, DataType.UINT8, 600, 21600, 1) // battery level
    cmds += zigbee.configureReporting(WINDOW_COVERING_CLUSTER, LIFT_POSITION_ATTR, DataType.UINT8, 2, 600, 1)       // window covering lift position
    cmds += zigbee.readAttribute(WINDOW_COVERING_CLUSTER, CONFIG_STATUS_ATTR)                                       // window covering config/status
    sendZigbeeCommands(cmds)

    refresh()
}

void refresh() {
    logTrace "refresh()"

    List<String> cmds = []
    if (!firmwareBuild()) {
        cmds += zigbee.readAttribute(BASIC_CLUSTER, SW_BUILD_ID_ATTR)        // no build in device data: ask the blind (battery scale)
    }
    cmds += zigbee.readAttribute(POWER_CONFIG_CLUSTER, BATTERY_PERCENTAGE_ATTR) // battery level
    cmds += zigbee.readAttribute(WINDOW_COVERING_CLUSTER, LIFT_POSITION_ATTR) // window covering lift position

    sendZigbeeCommands(cmds)
}

void installed() {
    logCfg "installed"
    runInMillis(1000, "configure")
}

void updated() {
    unschedule()
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
    // unschedule() also cancelled a pending settle (refresh or updateFinalState);
    // re-arm it so a blind that misses configure's read-back can't stay opening/closing.
    if (device.currentValue("windowShade") in ["opening", "closing"]) runIn(3, "updateFinalState", [overwrite: true])
    configure()
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    configure()
}

void open() {
    logTrace "open()"
    if (openMarginPct() > 0) {
        // the Up/Open command runs to the end stop, so open to the margin instead
        setLevel(100)
    } else {
        noteTarget(0)
        sendZigbeeCommands(zigbee.command(WINDOW_COVERING_CLUSTER, WC_OPEN_COMMAND))
    }
}

void on() {
    open()
}

void close() {
    logTrace "close()"
    noteTarget(100)
    sendZigbeeCommands(zigbee.command(WINDOW_COVERING_CLUSTER, WC_CLOSE_COMMAND))
}

void off() {
    close()
}

void setLevel(BigDecimal level, Integer rate = 0xFFFF) {
    setLevel(level as Integer, rate)
}

void setLevel(Integer level, Integer rate = 0xFFFF) {
    logTrace "setLevel(${level})"
    Integer lift = Math.max(100 - Math.min(Math.max(level, 0), 100), openMarginPct())
    noteTarget(lift)
    sendZigbeeCommands(zigbee.command(WINDOW_COVERING_CLUSTER, WC_SET_POSITION_COMMAND, zigbee.convertToHexString(lift, 2)))
}

void setPosition(BigDecimal value){
	setLevel(value)
}

void setPosition(Integer value){
	setLevel(value)
}

void startPositionChange(String direction) {
    logTrace "startPositionChange(${direction})"
    switch (direction) {
        case "open":
            open()
            break

        case "close":
            close()
            break

        default:
            logError "invalid position change direction ${direction}"
            break
    }
}

void stopPositionChange() {
    logTrace "stopPositionChange()"
    noteTarget(null)
    sendZigbeeCommands(zigbee.command(WINDOW_COVERING_CLUSTER, WC_STOP_COMMAND))
}

void setTiltLevel(BigDecimal tilt) {
    logWarn("setTiltLevel(${tilt}) unsupported on this device")
}

List<String> updateFirmware() {
    logOta 'Looking for firmware updates ...'
    logWarn '[IMPORTANT] Click the "Update Firmware" button immediately after pushing any button on the device in order to first wake it up!'
    return zigbee.updateFirmware()
}

// device message parsing

void parse(String description) {

    // Auto-Configure device after a code push: configure() will reset state.codeVersion.
    // runInMillis is overwrite-by-default, so a burst of parse() calls collapses to one
    // deferred configure once traffic settles.
    if (state.codeVersion != CODE_VERSION) {
        runInMillis 1500, 'autoConfigure'
    }

    state.lastRx = now()
    Map descMap = zigbee.parseDescriptionAsMap(description)
    logTrace "Receiving Zigbee message: ${descMap}"

    if (descMap.attrId != null) {
        // device attribute report
        parseAttributeReport(descMap)
        descMap.additionalAttrs?.each { add ->
            add.cluster = descMap.cluster
            parseAttributeReport(add)
        }
    } else if (descMap.profileId == "0000") {
        // ZigBee Device Object (ZDO) command
        logTrace("Unhandled ZDO command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    } else if (descMap.profileId == "0104" && descMap.clusterId != null) {
        // ZigBee Home Automation (ZHA) global command
        logTrace("Unhandled ZHA global command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    } else if (description?.startsWith('enroll request')) {
        logRx "Received enroll request"
    } else if (description?.startsWith('zone status')  || description?.startsWith('zone report')) {
        logRx "Zone status: $description"
    } else {
        logWarn("Unhandled unknown command ($description): cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    }
}

private void parseAttributeReport(Map descMap){
    Map map = [: ]

    // Main switch over all available cluster IDs
    //
    // fingerprint : inClusters: "0000,0001,0003,0004,0005,0020,0102,1000,FC7C"
    //
    switch (descMap.cluster) {
        case "0000":  // Basic cluster
            if (descMap.attrId == "4000") fillSoftwareBuild((descMap.value as String)?.trim())   // parseDescriptionAsMap gives a type-42 value as text
            break

        case "0001": // Power Configuration cluster
            int rawBattery = Integer.parseInt(descMap.value, 16)
            if (rawBattery == 0xFF) {   // ZCL: battery level unknown
                logDebug "battery level unknown (0xFF), no event"
                return
            }
            map.name = "battery"
            // the scale follows the firmware build; recomputed only when the build differs from the one it
            // was computed for (the hub updates firmwareMT after a firmware update)
            String build = firmwareBuild()
            if (state.batteryDivisor == null || state.batteryDivisorBuild != build) {
                state.batteryDivisor = batteryDivisorFor(build)
                state.batteryDivisorBuild = build
            }
            map.value = roundToDecimalPlaces(rawBattery / (state.batteryDivisor as double), 0) as int
            map.unit = "%"
            map.descriptionText = "battery is ${map.value}${map.unit}"
            break

        case "0003": // Identify cluster
        case "0004": // Groups cluster
        case "0005": // Scenes cluster
            break

        case "0020": // Poll Control cluster
            break

        case "0102": // Window Covering cluster
            switch (descMap.attrId) {
                case "0007":
                    handleConfigStatus(descMap)
                    return

                case "0008":
                    handleLiftPositionEvent(descMap)
                    return

                default:
                    break
            }
            break

        case "1000": // Touchlink cluster
        case "FC7C": // Manufacturer-specific cluster
        default:
            break
    }

    if (map) {
        updateDeviceAttribute(map)
    } else {
        logDebug("Unhandled attribute report - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
    }
}

private void handleLiftPositionEvent(Map descMap) {
    // lift percentage 0 is fully retracted; anything within the open margin reads as fully open
    int lift = zigbee.convertHexToInt(descMap.value)
    int currentLevel = (lift <= openMarginPct()) ? 100 : 100 - lift
    Integer lastLift = state.lastLift as Integer
    state.lastLift = lift
    interceptForeignOpen(lift, lastLift)
    Integer lastLevel = device.currentValue("level") as Integer
    boolean moved = (lastLevel != null && lastLevel != currentLevel)

    logRx "handleLiftPositionEvent - lift: ${lift} currentLevel: ${currentLevel} lastLevel: ${lastLevel} moved: ${moved}"

    updateDeviceAttribute(name: "level", value: currentLevel)
    updateDeviceAttribute(name: "position", value: currentLevel)

    if (currentLevel >= openThreshold) {
        updateDeviceAttribute(name: "windowShade", value: "open")
        updateDeviceAttribute(name: "switch", value: "on")
    } else if (currentLevel <= closedThreshold) {
        updateDeviceAttribute(name: "windowShade", value: "closed")
        updateDeviceAttribute(name: "switch", value: "off")
    } else if (moved) {
        String direction = (lastLevel < currentLevel) ? "opening" : "closing"
        updateDeviceAttribute(name: "windowShade", value: direction)
    }

    if (moved) {
        runIn(5, "refresh")
    } else {
        // settle windowShade to "partially open" once movement has stopped mid-range
        runIn(3, "updateFinalState", [overwrite: true])
    }
}

private void updateFinalState() {
    Integer level = device.currentValue("level") as Integer
    logDebug "updateFinalState: ${level}"

    // windowShade - ENUM ["opening", "partially open", "closed", "open", "closing", "unknown"]

    if (level == null) {
        logWarn "Shade level unknown"
        updateDeviceAttribute(name: "windowShade", value: "unknown")
        return
    }

    if (level >= openThreshold) {
        updateDeviceAttribute(name: "windowShade", value: "open")
        updateDeviceAttribute(name: "switch", value: "on")
    } else if (level <= closedThreshold) {
        updateDeviceAttribute(name: "windowShade", value: "closed")
        updateDeviceAttribute(name: "switch", value: "off")
    } else {
        updateDeviceAttribute(name: "windowShade", value: "partially open")
        updateDeviceAttribute(name: "switch", value: "off")
    }
}


// private methods

private int openMarginPct() {
    return (openMargin != null) ? Math.min(Math.max(openMargin as int, 0), 10) : 0
}

private void noteTarget(Integer lift) {
    state.targetLift = lift
    state.targetAt = (lift != null) ? now() : null
}

// Catch an upward move this driver did not command (the remote talks to the blind directly)
// before it reaches the end stop: a Go To Lift Percentage replaces the move's target.
private void interceptForeignOpen(int lift, Integer lastLift) {
    int margin = openMarginPct()
    if (margin == 0 || lastLift == null || lift >= lastLift) return   // not opening
    if (lift > INTERCEPT_ZONE_PCT || lift < margin) return            // not yet, or too late

    Integer target = state.targetLift as Integer
    boolean targetLive = target != null && state.targetAt != null && (now() - (state.targetAt as Long)) < TARGET_TTL_MS
    if (targetLive && lift >= target) return                          // our own move, still on course

    logInfo "opening past ${100 - lift}% without a command from this driver; stopping at the open margin"
    setLevel(100)
}

private void autoConfigure() {
    logVer "Detected driver version change"
    configure()
}

private void updateDeviceAttribute(Map evt) {
    if (evt.descriptionText == null) {
        String descText = "${evt.name} is ${evt.value}"
        if (evt.unit != null) descText += "${evt.unit}"
        evt.descriptionText = descText
    }
    sendEvent(evt)
    logInfo(evt.descriptionText)
}

private void handleConfigStatus(Map descMap) {
    if (descMap.value) {
        Integer configStatus = Integer.parseInt(descMap.value, 16)
        logRx "ConfigStatus: 0x${descMap.value} (${configStatus})"

        // Parse common ConfigStatus bits (vendor-specific implementation may vary)
        // Bit 0: Operational (0=Not Operational, 1=Operational)
        Boolean operational = (configStatus & 0x01) != 0

        // Bit 1: OnLine (0=Not Online, 1=Online)
        Boolean online = (configStatus & 0x02) != 0

        // Bit 2: Commands Reversed (0=Normal, 1=Reversed)
        Boolean commandsReversed = (configStatus & 0x04) != 0

        // Bit 3: Lift control is closed loop (0=Open Loop, 1=Closed Loop)
        Boolean liftClosedLoop = (configStatus & 0x08) != 0

        // Bit 4: Tilt control is closed loop (0=Open Loop, 1=Closed Loop)
        Boolean tiltClosedLoop = (configStatus & 0x10) != 0

        // Bit 5: Lift encoder controlled (0=Timer, 1=Encoder)
        Boolean liftEncoderControlled = (configStatus & 0x20) != 0

        // Bit 6: Tilt encoder controlled (0=Timer, 1=Encoder)
        Boolean tiltEncoderControlled = (configStatus & 0x40) != 0

        logRx "ConfigStatus decoded - Operational: ${operational}, Online: ${online}, CommandsReversed: ${commandsReversed}, LiftClosedLoop: ${liftClosedLoop}"

        // Update shade state based on operational status
        if (!operational) {
            //updateDeviceAttribute(name: "shadeState", value: "unknown")
            logWarn "Shade reports as not operational"
        }

        device.updateDataValue("operational", operational.toString())
        device.updateDataValue("commandsReversed", commandsReversed.toString())
        device.updateDataValue("liftClosedLoop", liftClosedLoop.toString())
    }
}

// The blind's build string, kept only when the hub has no build for the device; a value the hub set is never replaced.
private void fillSoftwareBuild(String build) {
    if (!build || firmwareBuild()) return
    logCfg "firmware build ${build} (read from the blind)"
    updateDataValue("softwareBuild", build)
    // a battery report taken before this reply used the default scale: read it again
    sendZigbeeCommands(zigbee.readAttribute(POWER_CONFIG_CLUSTER, BATTERY_PERCENTAGE_ATTR))
}

// The firmware build from the hub's device data: the file version at the end of firmwareMT
// (manufacturer-image type-version, as in 117C-1187-24040013), else softwareBuild.
private String firmwareBuild() {
    String mt = getDataValue("firmwareMT")
    String v = mt ? mt.tokenize("-").last() : null
    return v ?: getDataValue("softwareBuild")
}


// ZCL battery percentage is in half-percent steps (0-200); IKEA blind firmware before 24.4.13 sends 0-100.
// The build comes as IKEA's 8-digit file version (24040013 = 24.4.13: two digits, two digits, four, as
// in firmwareMT) or as a dotted version (24.4.13, the form softwareBuild takes on other IKEA devices).
// An unknown or unparseable build gets the ZCL scale.
@CompileStatic
static double batteryDivisorFor(String build) {
    String b = build?.trim()
    if (!b) return 2.0d
    int[] v = null
    if (b ==~ /\d{8}/) {
        v = [b.substring(0, 2) as int, b.substring(2, 4) as int, b.substring(4) as int] as int[]
    } else {
        java.util.regex.Matcher m = (b =~ /^(\d{1,9})\.(\d{1,9})(?:\.(\d{1,9}))?$/)
        if (m.find()) v = [m.group(1) as int, m.group(2) as int, (m.group(3) ?: "0") as int] as int[]
    }
    if (v == null) return 2.0d
    int[] cut = [24, 4, 13] as int[]
    for (int i = 0; i < 3; i++) {
        if (v[i] != cut[i]) return (v[i] < cut[i]) ? 1.0d : 2.0d
    }
    return 2.0d
}

@CompileStatic
private double roundToDecimalPlaces(double decimalNumber, int decimalPlaces = 2) {
    double scale = Math.pow(10, decimalPlaces)
    return (Math.round(decimalNumber * scale) as double) / scale
}

private void sendZigbeeCommands(List<String> cmds) {
    if (cmds.empty) return
    logTrace "Sending Zigbee messages: ${cmds}"
    state.lastTx = now()
    sendHubCommand(new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE))
}

void logsOff() {
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

// ── Logging ───────────────────────────────────────────────────────────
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


/*

 ZCL reference info for clusters used by this device driver

 "0001": // Power Config

 Id Name Type Range Acc Def M/O
 0x0020 BatteryVoltage uint8 0x00 to 0xff R non O
 0x0021 BatteryPercentageRemaining uint8 0x00 to 0xff RP 0 O

 "0020": // Poll Control cluster

 Id Name Type Range Acc Default M/O
 0x0000 Check-inInterval uint32 0x0 to 0x6E0000 RW 0x3840 (1 hr.) M
 0x0001 LongPoll Interval uint32 0x04 to 0x6E0000 R 0x14 (5 sec) M
 0x0002 ShortPollInterval uint16 0x01 to 0xffff R 0x02 (2 qs) M
 0x0003 FastPollTimeout uint16 0x01 to 0xffff RW 0x28 (10 sec.) M
 0x0004 Check-inIntervalMin uint32 - R 0 O
 0x0005 LongPollIntervalMin uint32 - R 0 O
 0x0006 FastPollTimeoutMax uint16 - R 0 O

 "0102": // Window Covering cluster

 Id Name Type Range Acc Default M/O
 0x0000 WindowCoveringType enum8 desc R 0 M
 0x0001 PhysicalClosedLimit – Lift uint16 0x0000 – 0xffff R 0 O
 0x0002 PhysicalClosedLimit – Tilt uint16 0x0000 – 0xffff R 0 O
 0x0003 CurrentPosition – Lift uint16 0x0000 – 0xffff R 0 O
 0x0004 Current Position – Tilt uint16 0x0000 – 0xffff R 0 O
 0x0005 Number of Actuations – Lift uint16 0x0000 – 0xffff R 0 O
 0x0006 Number of Actuations – Tilt uint16 0x0000 – 0xffff R 0 O
 0x0007 Config/Status map8 desc R desc M
 0x0008 Current Position Lift Percentage uint8 0-100 RSP FF136 M*
 0x0009 Current Position Tilt Percentage uint8 0-100 RSP FF M*

 */
