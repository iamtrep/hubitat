// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 *  Sinope Dimmer DM2500ZB Device Driver for Hubitat Elevation
 *
 *  Specs for this device : https://support.sinopetech.com/en/1.2.3.3/
 */

import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap
import groovy.transform.CompileStatic
import com.hubitat.app.DeviceWrapper
import com.hubitat.app.ChildDeviceWrapper
import com.hubitat.hub.domain.Event
import java.math.RoundingMode

@Field static final String CODE_VERSION = "0.0.37"
// The values commands asked for, for the event type (shared block digital-type).
@Field static final ConcurrentHashMap<String, Map> DIGITAL_EXPECTED = new ConcurrentHashMap<>()
// How long level reports after a command count as digital: the device fades in steps.
@Field static final long LEVEL_FADE_WINDOW_MS = 10000L
// device.id -> deadline (ms) of an off fade. Turning off, by command or a short Down press, makes the
// device report falling levels and then its stored level (or 0) about 5 s later; none of these is a
// level change, so level reports are ignored until the deadline.
@Field static final ConcurrentHashMap<String, Long> OFF_FADE_UNTIL = new ConcurrentHashMap<>()
@Field static final long OFF_FADE_WINDOW_MS = 8000L

metadata {
    definition(
        name: "Sinope Dimmer (DM2500ZB)",
        namespace: "iamtrep",
        author: "pj",
        description: "Zigbee dimmer switch",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/drivers/sinope/Sinope_DM2500ZB.groovy"
    ) {
		capability "Actuator"
		capability "Configuration"
        capability "Initialize"
        capability "Refresh"

        capability "DoubleTapableButton"
        capability "EnergyMeter"
        capability "HoldableButton"
        capability "Light"
        capability "PushableButton"
        capability "ReleasableButton"
        capability "Switch"
        capability "SwitchLevel"

        attribute "deviceTemperature", "number"
        attribute "onTime", "number"
        // Sinopé keypad lockout (0xFF01/0x0002). true: the paddle no longer controls the load, and each press
        // still sends button events (smart bulb mode). false: the paddle operates the load.
        attribute "keypadLock", "enum", ["true", "false"]

        command "keypadLock", [[name: "Smart bulb mode: the paddle no longer controls the load and each press sends button events."]]
        command "keypadUnlock", [[name: "The paddle operates the load again."]]

        command "setOnIntensity", [[name: "onIntensity", type: "NUMBER", description: "Dimmer intensity when switch is turned ON", constraints: ["NUMBER"]]]

        command "setOnLedIntensity", [[name: "onLedIntensity", type: "NUMBER", description: "LED intensity when switch is ON", constraints: ["NUMBER"]]]
        command "setOnLedColor", [[name:"On LED Color*", type:"ENUM", description:"Color of the LED when the device is off", constraints:["Amber","Fuchsia","Lime","Pearl","Blue"]]]
        command "setOffLedIntensity", [[name: "offLedIntensity", type: "NUMBER", description: "LED intensity when switch is OFF", constraints: ["NUMBER"]]]
        command "setOffLedColor", [[name:"Off LED Color*", type:"ENUM", description:"Color of the LED when the device is off", constraints:["Amber","Fuchsia","Lime","Pearl","Blue"]]]


        preferences {
            input(name: "prefKeypadLock", title: "Smart bulb mode (keypad lockout)", type: "bool", defaultValue: false,
                  description: "On: the paddle no longer controls the load and each press sends button events, for automations such as smart bulbs on an always powered circuit. Off: the paddle operates the load.")

            input(name: "prefAutoOffTimer", title: "Auto-off timer", type: "enum", defaultValue: 0, options: constTimerPrefMap,
                  description: "Set the dimmer to turn off automatically after specified amount of time")

            input(name: "prefConnectedLoad", title: "Connected load (W)", type: "number", range: "0..65535",
                  description: "Total wattage of the lights on this dimmer. The dimmer can't measure its load; it estimates the energy report from this value. 0 means not set")

            input(name: "prefOnLedColor", title: "On LED Color", type: "enum", defaultValue: 4, options: constLedColorPrefMap)
            input(name: "prefOnLedIntensity", title: "LED intensity when ON", type: "number", defaultValue: 48, range: "0..100")

            input(name: "prefOffLedColor", title: "Off LED Color", type: "enum", defaultValue: 1, options: constLedColorPrefMap)
            input(name: "prefOffLedIntensity", title: "LED intensity when OFF", type: "number", defaultValue: 48, range: "0..100")

            input(name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true)
            input(name: "debugEnable", type: "bool", title: "Enable debug logging info", defaultValue: false, required: true, submitOnChange: true)
            if (debugEnable) {
                input(name: "traceEnable", type: "bool", title: "Enable trace logging info", defaultValue: false,
                      description: "For driver development/troubleshooting purposes")
            }
        }

        fingerprint profileId: "0104", endpointId:"01", inClusters: "0000,0002,0003,0004,0005,0006,0008,0702,0B05,FF01", outClusters: "0003,0004,0019", manufacturer: "Sinope Technologies", model: "DM2500ZB", deviceJoinName: "Sinope Dimmer DM2500ZB"

    }
}

// Constants

// ZCL global command codes the device sends back as routine acks to outbound writes/configures.
// Recognized so parse() can log them concisely (with status) rather than as "Unhandled".
@Field static final Map<String, String> constZclAckCmdNames = [
    "04": "Write Attributes Response",
    "07": "Configure Reporting Response",
    "09": "Read Reporting Configuration Response",
    "0B": "Default Response"
]

@Field static final Map constLedColorMap = ["0AFFDC": "Lime", "Lime": "0AFFDC",
                                            "000A4B": "Amber", "Amber" : "000A4B",
                                            "0100A5": "Fuchsia", "Fuchsia": "0100A5",
                                            "64FFFF": "Pearl", "Pearl": "64FFFF",
                                            "FFFF00": "Blue", "Blue": "FFFF00"]

@Field static final Map constLedColorPrefMap = [0: "Lime", "Lime": 0,
                                                1: "Amber", "Amber": 1,
                                                2: "Fuchsia", "Fuchsia": 2,
                                                3: "Pearl", "Pearl": 3,
                                                4: "Blue", "Blue": 4]

@Field static final Map constTimerPrefMap = [0: "disabled",
                                             1: "1 min",
                                             2: "2 min",
                                             3: "5 min",
                                             4: "10 min",
                                             5: "15 min",
                                             6: "30 min",
                                             7: "1h",
                                             8: "2h",
                                             9: "3h"]

@Field static final Map constTimerValueMap = [0: 0,
                                              1: 60,
                                              2: 120,
                                              3: 300,
                                              4: 600,
                                              5: 900,
                                              6: 1800,
                                              7: 3600,
                                              8: 7200,
                                              9: 10800]

// Driver installation, device config & update

void installed() {
    // called when device is first created with this driver
    initialize()
    configure()
}

void updated() {
    // called when preferences are saved: install and Save converge on initialize()
    unschedule()
    initialize()
    applyPreferences()
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
}

// Writes the preferences that are set to the device
private void applyPreferences() {
    try {
        if (settings.prefKeypadLock != null) {
            settings.prefKeypadLock ? keypadLock() : keypadUnlock()
        }

        if (settings.prefAutoOffTimer != null) {
            setAutoOffTimer(constTimerValueMap[settings.prefAutoOffTimer as int])
        }

        if (settings.prefConnectedLoad != null) {
            setConnectedLoad(settings.prefConnectedLoad as Integer)
        }

        if (settings.prefOnLedColor != null) {
            setOnLedColor(constLedColorPrefMap[settings.prefOnLedColor as int])
        }

        if (settings.prefOffLedColor != null) {
            setOffLedColor(constLedColorPrefMap[settings.prefOffLedColor as int])
        }

        if (settings.prefOnLedIntensity != null) {
            setOnLedIntensity(settings.prefOnLedIntensity as int)
        }

        if (settings.prefOffLedIntensity != null) {
            setOffLedIntensity(settings.prefOffLedIntensity as int)
        }
    } catch (Throwable t) {
        logError("applyPreferences() failed: ${t.message}")
    }
}

void uninstalled() {
    // called when device is removed
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    initialize()
    applyPreferences()
    configure()
}

// Capabilities

void configure() {
    logTrace("configure()")

    state.codeVersion = CODE_VERSION
    // Left behind by the getNeighbors/getRoutes commands removed in June 2026.
    state.remove('neighborTable')
    state.remove('routeTable')
    state.debugMode = debugMode
    state.remove('energyDelivered')

    try
    {
        unschedule()
    }
    catch (e)
    {
        logError("unschedule() threw an exception ${e}")
    }
    if (debugEnable || traceEnable) runIn(1800, "logsOff")

    List<String> cmds = []

    // Configure device attribute self-reporting
    // Device temperature (0x0002) is not configured: the device answers UNREPORTABLE_ATTRIBUTE (0x8C); refreshEnergyReport() reads it
    cmds += zigbee.configureReporting(0x0006, 0x0000, DataType.BOOLEAN, 0, 43200) // switch state
    cmds += zigbee.configureReporting(0x0008, 0x0000, DataType.UINT8, 0, 43200)   // switch level
    // The device answers INVALID_FIELD (0x85) to this config without a reportable change
    cmds += zigbee.configureReporting(0x0702, 0x0000, DataType.UINT48, 60, 1800, 10)  // energy (Wh)
    cmds += zigbee.configureReporting(0xFF01, 0x0054, DataType.ENUM8, 0, 0, null, [mfgCode: "0x119C"])  // button action report
    // device rejects this report config with INVALID_FIELD (status 0x85 in the Configure
    // Reporting Response); kept so the request is on record and so a future firmware that lifts
    // the restriction starts honoring it without a driver change
    cmds += zigbee.configureReporting(0xFF01, 0x0090, DataType.UINT32, 0, 1800, null, [mfgCode: "0x119C"])  // on-time

    sendZigbeeCommands(cmds)

    unschedule("refreshEnergyReport")
    runIn(1800, "refreshEnergyReport")

    // Read some attributes right away
    refresh()
}

void initialize() {
    // Convergence body — install + hub-restart route here. configure() is
    // NOT called from initialize(): re-binding + reconfiguring on every hub
    // startup wastes radio bandwidth (ARCHITECTURE.md "Driver lifecycle").
    logTrace("initialize()")

    clearDigital()
    OFF_FADE_UNTIL.remove(device.id as String)
    sendEvent(name:"numberOfButtons", value: 2, isStateChange: true)
    // One-shot runIn chain: a run that fell due while the hub was down is dropped, ending the chain
    runIn(1800, "refreshEnergyReport")
}

void refresh() {
    List<String> cmds = []

    cmds += zigbee.readAttribute(0x0002, 0x0000) // device temperature
    cmds += zigbee.readAttribute(0x0006, 0x0000) // switch state
    cmds += zigbee.readAttribute(0x0008, 0x0000) // switch level
    cmds += zigbee.readAttribute(0x0702, 0x0000) // energy (Wh)

    cmds += zigbee.readAttribute(0xFF01, 0x0050, [mfgCode: "0x119C"]) // LED on colour
    cmds += zigbee.readAttribute(0xFF01, 0x0051, [mfgCode: "0x119C"]) // LED off colour
    cmds += zigbee.readAttribute(0xFF01, 0x0052, [mfgCode: "0x119C"]) // LED on intensity
    cmds += zigbee.readAttribute(0xFF01, 0x0053, [mfgCode: "0x119C"]) // LED off intensity
    cmds += zigbee.readAttribute(0xFF01, 0x0002, [mfgCode: "0x119C"]) // keypad lock
    cmds += zigbee.readAttribute(0xFF01, 0x00A0, [mfgCode: "0x119C"]) // auto-off timer
    cmds += zigbee.readAttribute(0xFF01, 0x0119, [mfgCode: "0x119C"]) // connected load

    cmds += zigbee.readAttribute(0xFF01, 0x0090, [mfgCode: "0x119C"]) // on-time (s)

    sendZigbeeCommands(cmds)
}

// Energy is not read here: the device reports it at least every 30 minutes (configure())
void refreshEnergyReport() {
    List<String> cmds = []
    cmds += zigbee.readAttribute(0x0002, 0x0000) // device temperature
    cmds += zigbee.readAttribute(0xFF01, 0x0090, [mfgCode: "0x119C"]) // on-time (s)
    sendZigbeeCommands(cmds)
    runIn(1800, "refreshEnergyReport")
}

// on/off/setLevel each affect BOTH the on/off (0006) and level (0008) state on a
// dimmer — turning on restores the level, and setLevel from off turns the load on —
// so on and setLevel record what they expect of both attributes. Each chains a directed
// readAttribute of 0006, which also satisfies the platform's command-retry watchdog (a
// no-op command emits only a Default Response, no on-change report, and the watchdog
// gives up after 5 retries); the read-back also clears the record of a no-op command.
// off records only the switch and starts an off fade: its level reports are fade values,
// not changes, so it reads no level either.
// A read that reflects an unchanged value is filtered by the changed-gate in
// parseAttributeReport, so the confirming reads add no spurious events.
void on() {
    OFF_FADE_UNTIL.remove(device.id as String)
    List<String> cmds = []
    cmds += zigbee.on()
    cmds += zigbee.readAttribute(0x0006, 0x0000)
    cmds += zigbee.readAttribute(0x0008, 0x0000)
    expectDigital("switch", "on")
    // The device fades up to a level this command did not name, in steps over about 6 s:
    // any level report in the window is digital.
    expectDigital("level", null, LEVEL_FADE_WINDOW_MS)
    sendZigbeeCommands(cmds)
}

void off() {
    List<String> cmds = []
    cmds += zigbee.off()
    cmds += zigbee.readAttribute(0x0006, 0x0000)
    // The device doesn't report its energy at once; read it after the off
    cmds += zigbee.readAttribute(0x0702, 0x0000)
    markOffFade()
    expectDigital("switch", "off")
    sendZigbeeCommands(cmds)
}

void setLevel(String level, String duration = '0') {
    setLevel(Integer.parseInt(level), Integer.parseInt(duration))
}

void setLevel(BigDecimal level, BigDecimal duration = 0) {
    expectDigital("switch", level > 0 ? "on" : "off")
    if (level > 0) {
        OFF_FADE_UNTIL.remove(device.id as String)
        // The device reports levels on the way, even with no duration (a turn-on fade took
        // about 6 s), so every level report in the window belongs to this command.
        BigDecimal seconds = duration ?: 0
        expectDigital("level", null, Math.max(LEVEL_FADE_WINDOW_MS, (seconds * 1000 + 3000) as long))
    } else {
        markOffFade()
    }
    List<String> cmds = []
    cmds += zigbee.setLevel(level.intValue(), fadeToRate(duration))
    //logTrace("zigbee.setLevel($level,$duration) = $cmds")
    cmds += zigbee.readAttribute(0x0006, 0x0000)
    cmds += zigbee.readAttribute(0x0008, 0x0000)
    sendZigbeeCommands(cmds)
}

// zigbee.setLevel takes the rate in tenths of a second as an Integer; Hubitat's duration is seconds.
@CompileStatic
private static int fadeToRate(BigDecimal seconds) {
    return seconds == null ? 0 : Math.round(seconds.floatValue() * 10f)
}

// Kept for clear jobs scheduled by 0.0.25 and earlier.
private void clearSwitchTypeDigital() { }

private void clearLevelTypeDigital() { }

private void markOffFade() {
    OFF_FADE_UNTIL.put(device.id as String, now() + OFF_FADE_WINDOW_MS)
}

private boolean offFading() {
    Long until = OFF_FADE_UNTIL.get(device.id as String)
    return until != null && now() < until
}

void push(Integer buttonNumber) {
    String buttonName = buttonNumber == 1 ? "Up" : "Down"
    String desc = "$buttonName was pushed"
	sendEvent(name:"pushed", value: buttonNumber, type: "digital", descriptionText: desc, isStateChange: true)
}

void hold(Integer buttonNumber) {
    String buttonName = buttonNumber == 1 ? "Up" : "Down"
    String desc = "$buttonName was held"
	sendEvent(name:"held", value: buttonNumber, type: "digital", descriptionText: desc, isStateChange: true)
}

void release(Integer buttonNumber) {
    String buttonName = buttonNumber == 1 ? "Up" : "Down"
    String desc = "$buttonName was released"
	sendEvent(name:"released", value: buttonNumber, type: "digital", descriptionText: desc, isStateChange: true)
}

void doubleTap(Integer buttonNumber) {
    String buttonName = buttonNumber == 1 ? "Up" : "Down"
    String desc = "$buttonName was double-tapped"
	sendEvent(name:"doubleTapped", value: buttonNumber, type: "digital", descriptionText: desc, isStateChange: true)
}

// Custom commands

void keypadLock() {
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x0002, DataType.ENUM8, 1, [mfgCode: "0x119C"])
    sendZigbeeCommands(cmds)
}

void keypadUnlock() {
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x0002, DataType.ENUM8, 0, [mfgCode: "0x119C"])
    sendZigbeeCommands(cmds)
}

void setAutoOffTimer(Integer duration) {
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x00A0, DataType.UINT32, duration, [mfgCode: "0x119C"])
    logTrace("setAutoOffTimer($duration) => $cmds")
    sendZigbeeCommands(cmds)
}

private void setConnectedLoad(Integer watts) {
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x0119, DataType.UINT16, watts, [mfgCode: "0x119C"])
    cmds += zigbee.readAttribute(0xFF01, 0x0119, [mfgCode: "0x119C"])
    logTrace("setConnectedLoad($watts) => $cmds")
    sendZigbeeCommands(cmds)
}

void setOnIntensity(Integer intensity) {
    // todo
}

void setOnLedColor(String color) {
    String attrHex = constLedColorMap[color]
    logDebug("Setting ON led color to $color ($attrHex)")
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x0050, DataType.UINT24, attrHex, [mfgCode: "0x119C"])
    sendZigbeeCommands(cmds)
}

void setOnLedIntensity(Integer intensity) {
    String hexIntensity = percentToHex(intensity)
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x0052, DataType.UINT8, hexIntensity, [mfgCode: "0x119C"])
    sendZigbeeCommands(cmds)
}

void setOffLedColor(String color) {
    String attrHex = constLedColorMap[color]
    logDebug("Setting OFF led color to $color ($attrHex)")
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x0051, DataType.UINT24, attrHex, [mfgCode: "0x119C"])
    sendZigbeeCommands(cmds)
}

void setOffLedIntensity(Integer intensity) {
    String hexIntensity = percentToHex(intensity)
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x0053, DataType.UINT8, hexIntensity, [mfgCode: "0x119C"])
    sendZigbeeCommands(cmds)
}

// Device Event Parsing

void parse(String description) {
    // configure() records the version, so a lost job is armed again by a later frame, at most once a minute
    if (state.codeVersion != CODE_VERSION && now() - ((state.reconfigArmedAt ?: 0L) as long) >= 60000L) {
        state.reconfigArmedAt = now()
        state.remove('switchTypeDigital')
        state.remove('levelTypeDigital')
        runInMillis(1500, 'autoConfigure', [misfire: "ignore"])
    }

    Map descMap = zigbee.parseDescriptionAsMap(description)
    logTrace("parse() - description = ${descMap}")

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
        String ackName = constZclAckCmdNames[descMap.command]
        if (ackName) {
            // Default Response (0x0B) payload is [cmd-being-acked, status]; everything else (04/07/09) starts with status
            String status
            if (descMap.command == "0B" && descMap.data?.size() >= 2) {
                status = "${descMap.data[1]} (ack of cmd=${descMap.data[0]})"
            } else {
                status = descMap.data ? descMap.data[0] : "?"
            }
            logTrace("${ackName} for cluster ${descMap.clusterId} status=${status}")
        } else {
            logTrace("Unhandled ZHA global command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
        }
    } else if (description?.startsWith('enroll request')) {
        logRx "Received enroll request"
    } else if (description?.startsWith('zone status')  || description?.startsWith('zone report')) {
        logRx "Zone status: $description"
    } else {
        logWarn("Unhandled unknown command ($description): cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    }
}


// Button numbers are 1-based per Hubitat convention (button 1 = Up paddle, 2 = Down).
// Every gesture starts with a press-down code (01 Up, 11 Down) that carries no gesture, so it
// raises no event; the code after it says whether the press was a tap, a hold or a double tap.
@Field static final List<String> buttonPressDownCodes = ["01", "11"]
@Field static final Map<String, Map<String, Object>> buttonActionMap = [
    "02": [buttonEvent: "pushed", buttonIndex: 1, description: "Up was pushed"],
    "03": [buttonEvent: "held", buttonIndex: 1, description: "Up was held"],
    "04": [buttonEvent: "doubleTapped", buttonIndex: 1, description: "Up was double-tapped"],
    "12": [buttonEvent: "pushed", buttonIndex: 2, description: "Down was pushed"],
    "13": [buttonEvent: "held", buttonIndex: 2, description: "Down was held"],
    "14": [buttonEvent: "doubleTapped", buttonIndex: 2, description: "Down was double-tapped"]
]

private void parseAttributeReport(Map descMap) {
    Map map = [:]

    // Main switch over all available cluster IDs
    //
    // fingerprint : inClusters: "0000,0002,0003,0004,0005,0006,0008,0702,0B05,FF01"
    //
    switch (descMap.cluster) {
        case "0000":  // Basic cluster
            break

        case "0002": // Device Temperature Configuration cluster
            if (descMap.attrId == "0000") {
                map.name = "deviceTemperature"
                map.value = getTemperature(descMap.value)
                map.unit = getTemperatureScale()
                map.descriptionText = "Device temperature is ${map.value}${map.unit}"
            }
            break

        case "0003": // Identify cluster
        case "0004": // Groups cluster
        case "0005": // Scenes cluster
            break

        case "0006": // On/Off cluster
            if (descMap.attrId == "0000") {
                String newVal = descMap.value == "00" ? "off" : "on"
                String curVal = device.currentValue("switch")
                boolean changed = (curVal != newVal)
                map.name = "switch"
                map.value = newVal
                // reportType runs on every report, so the read-back of a command that changed
                // nothing clears its record; only a change carries the type.
                String type = reportType("switch", newVal)
                if (changed) map.type = type
                // "was turned" only when this report represents a real state change vs the
                // platform's current value; otherwise it's a status/scheduled report and the
                // digital-vs-physical label doesn't apply (no source action triggered it).
                map.descriptionText = changed
                    ? "Switch was turned ${newVal} [${map.type}]"
                    : "Switch is ${newVal}"
            }
            break

        case "0008": // Level Control cluster
            switch (descMap.attrId) {
                case "0000":
                    // Current level (0-255)
                    Integer dimmerLevel = scaleHexValue(descMap.value)
                    // reportType runs on every report, dropped ones included (a fade's record covers
                    // all its steps); only a change carries the type.
                    String type = reportType("level", dimmerLevel)
                    // Turning on from off reports level 0 before the real level, and a paddle off ends
                    // on 0; level stays at the last on level while off, so a 0 is never published.
                    // arch:ok send-every-device-report: DM2500ZB firmware ignores its level reporting
                    // configuration and sends level 0 and the steps of an off fade
                    if (dimmerLevel == 0) {
                        logRx("Level 0 report ignored")
                        return
                    }
                    if (offFading()) { // arch:ok send-every-device-report: DM2500ZB off fade, as above
                        logRx("Level ${dimmerLevel}% during an off fade ignored")
                        return
                    }
                    Integer curLevel = device.currentValue("level") as Integer
                    boolean changed = (curLevel != dimmerLevel)
                    map.name = "level"
                    map.value = dimmerLevel
                    map.unit = "%"
                    if (changed) map.type = type
                    map.descriptionText = changed
                        ? "Dimmer level was set to ${dimmerLevel}% [${map.type}]"
                        : "Dimmer level is ${dimmerLevel}%"
                    break

                case "0011":
                    // "On" level (preset) - TODO
                    Integer dimmerLevel = scaleHexValue(descMap.value)
                    logRx("On level preset = $dimmerLevel - IGNORED")
                    break

                default:
                    break
            }
            break

        case "0702": // Metering cluster
            switch (descMap.attrId) {
                case "0000":
                    // Wh (UnitOfMeasure kWh, Multiplier 1, Divisor 1000). The dimmer can't measure its
                    // load: this is its estimate from the Connected load setting.
                    map.name = "energy"
                    map.value = getEnergy(descMap.value)
                    map.unit = "kWh"
                    map.descriptionText = "Cumulative energy delivered is ${map.value} ${map.unit}"
                    break

                default:
                    break
            }
            break

        case "0B05": // Diagnostics cluster
            break

        case "FF01": // Manufacturer-specific cluster
            switch (descMap.attrId) {
                case "0002": // keypad lockout: true is smart bulb mode, presses arrive only as button events (0x0054)
                    boolean locked = (descMap.value != "00")
                    map.name = "keypadLock"
                    map.value = locked
                    map.descriptionText = locked ? "Keypad was locked" : "Keypad was unlocked"
                    if ((prefKeypadLock == true) != locked) {
                        device.updateSetting('prefKeypadLock', [value: locked.toString(), type: 'bool'])
                    }
                    break

                case "0050": // on LED color
                    String color = constLedColorMap[descMap.value]
                    if (color == null) {  // not one the preference offers: keep the saved choice
                        logRx("On LED color is ${descMap.value}, not one the preference offers")
                        return
                    }
                    device.updateSetting('prefOnLedColor', [value: "${constLedColorPrefMap[color]}", type: 'enum'])
                    logRx("On LED color was set to $color => ${constLedColorPrefMap[color]} (${descMap.value})")
                    return

                case "0051": // off LED color
                    String color = constLedColorMap[descMap.value]
                    if (color == null) {  // not one the preference offers: keep the saved choice
                        logRx("Off LED color is ${descMap.value}, not one the preference offers")
                        return
                    }
                    device.updateSetting('prefOffLedColor', [value: "${constLedColorPrefMap[color]}", type: 'enum'])
                    logRx("Off LED color was set to $color => ${constLedColorPrefMap[color]} (${descMap.value})")
                    return

                case "0052": // on LED intensity
                    Integer ledIntensity = scaleHexValue(descMap.value)
                    device.updateSetting('prefOnLedIntensity', [value: ledIntensity, type: 'number'])
                    logRx("On LED intensity was set to $ledIntensity% (0x${descMap.value})")
                    return

                case "0053": // off LED intensity
                    Integer ledIntensity = scaleHexValue(descMap.value)
                    device.updateSetting('prefOffLedIntensity', [value: ledIntensity, type: 'number'])
                    logRx("Off LED intensity was set to $ledIntensity% (0x${descMap.value})")
                    return

                case "0054": // action report (press-down, then pushed/held/double tapped)
                    if (descMap.value in buttonPressDownCodes) {
                        // A short Down press turns the load off
                        if (descMap.value == "11") markOffFade()
                        else OFF_FADE_UNTIL.remove(device.id as String)
                        logRx("Paddle press-down (${descMap.value})")
                        return
                    }
                    Map<String, Object> action = buttonActionMap[descMap.value]
                    if (action) {
                        map.name = action.buttonEvent
                        map.value = action.buttonIndex
                        map.descriptionText = action.description
                        map.type = "physical"
                        map.isStateChange = true
                    } else {
                        logRx("Unknown button action report ${descMap}")
                    }
                    break

                case "0090": // seconds the load has been on; not energy, whatever ConnectedLoad says
                    map.name = "onTime"
                    map.value = Long.parseLong(descMap.value, 16)
                    map.unit = "s"
                    map.descriptionText = "Load on-time is ${map.value} s"
                    break

                case "00A0": // auto-off timer setting
                    Integer seconds = Integer.parseInt(descMap.value, 16)
                    Object timerKey = constTimerValueMap.find { it.value == seconds }?.key
                    logRx("Auto-off timer is ${seconds}s (pref key ${timerKey})")
                    if (timerKey != null && (prefAutoOffTimer ?: 0).toString() != timerKey.toString()) {
                        device.updateSetting('prefAutoOffTimer', [value: timerKey.toString(), type: 'enum'])
                    }
                    return

                case "0119": // connected load (W); the energy report is estimated from it
                    Integer watts = Integer.parseInt(descMap.value, 16)
                    if (prefConnectedLoad == null || (prefConnectedLoad as Integer) != watts) {
                        device.updateSetting('prefConnectedLoad', [value: watts, type: 'number'])
                    }
                    logRx("Connected load is ${watts} W")
                    return

                    // TODO
                case "0010": // on intensity
                case "0055": // minimum intensity (0 - 3000)
                case "0058": // double-up = full (0=off, 1=on)
                case "00A1": // current remaining timer seconds
                case "0200": // status (always zero)
                    logRx("Unhandled manufacturer-specific attribute report: ${descMap}")
                    break

                default:
                    logRx("Unknown manufacturer-specific attribute report: ${descMap}")
                    break
            }
            break

        default:
            break
    }

    if (map) {
        if (map.descriptionText) logInfo("${map.descriptionText}")
        sendEvent(map)
    } else {
        logRx("Unhandled attribute report - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
    }
}

// Private methods

private void autoConfigure() {
    logVer "Detected driver version change"
    initialize()
    applyPreferences()
    configure()
}

private void sendZigbeeCommands(List cmds) {
    hubitat.device.HubMultiAction hubAction = new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE)
    sendHubCommand(hubAction)
}

private double getEnergy(String value) {
    if (value != null) {
        Long energy = Long.parseLong(value, 16)
        BigDecimal kWh = new BigDecimal(energy.toDouble() / 1000.0 as double)
        kWh = kWh.setScale(3, RoundingMode.HALF_UP)
        logTrace("getEnergy($value) = $energy => $kWh")
        return kWh.doubleValue()
    }
    return 0
}

// Cluster 0x0002 attribute 0x0000 is INT16: a chip reading below 0 C arrives as FFxx.
@CompileStatic
private static int hexToSignedInt16(String hex) {
    int v = Integer.parseInt(hex, 16)
    return v > 0x7FFF ? v - 0x10000 : v
}

private Long getTemperature(String value) {
    if (value == null) {
        return null
    }
    int celsius = hexToSignedInt16(value)
    if (getTemperatureScale() == "C") {
        return (long) celsius
    } else {
        return Math.round(celsiusToFahrenheit(celsius))
    }
}

@CompileStatic
private String reverseHexString(String hexString) {
	String reversed = ""
	for (int i = hexString.length(); i > 0; i -= 2) {
		reversed += hexString.substring(i - 2, i )
	}
	return reversed
}

// Two digits always: writeAttribute copies a String value as given, so "c" would be a half byte.
@CompileStatic
private static String percentToHex(Integer percentValue) {
	BigDecimal hexValue = (percentValue * 255) / 100
	hexValue = hexValue < 0 ? 0 : hexValue
	hexValue = hexValue > 255 ? 255 : hexValue
	return String.format("%02x", hexValue.intValue())
}

@CompileStatic
private Integer scaleHexValue(String hexValue, double scale = 100.0, double max = 255.0) {
    return Math.round(Integer.parseInt(hexValue, 16).toDouble() * scale / max) as Integer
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

// Call before sending the command. `value` is what the attribute should become (null: any
// value until the deadline). `ep` keeps endpoints of a multi-endpoint device apart.
void expectDigital(String attr, Object value, long windowMs = 5000L, String ep = null) {
    DIGITAL_EXPECTED.put(digitalKey(attr, ep), [value: value?.toString(), until: now() + windowMs])
}

// The type for a report of `attr` = `value`. Values compare as text.
String reportType(String attr, Object value, String ep = null) {
    String key = digitalKey(attr, ep)
    Map e = DIGITAL_EXPECTED.get(key)
    if (e == null) return "physical"
    if (now() >= (e.until as long)) {
        DIGITAL_EXPECTED.remove(key, e)
        return "physical"
    }
    if (e.value == null) return "digital"
    if (e.value != value?.toString()) return "physical"
    DIGITAL_EXPECTED.remove(key, e)
    return "digital"
}

// Drops this device's records, for installed() and updated().
void clearDigital() {
    String prefix = "${device.id}/"
    DIGITAL_EXPECTED.keySet().findAll { String k -> k.startsWith(prefix) }.each { DIGITAL_EXPECTED.remove(it) }
}

String digitalKey(String attr, String ep) {
    return ep ? "${device.id}/${ep}/${attr}" : "${device.id}/${attr}"
}
