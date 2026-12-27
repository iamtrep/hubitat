/*
 *  Sinope Water Valve VA422xZB Hubitat Device Driver - with support for FS422x Flow Sensor
 *
 *  Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License. You may obtain a copy of the License at:
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software distributed under the License is distributed
 *  on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License
 *  for the specific language governing permissions and limitations under the License.
 *
 *  Specs for this device : https://support.sinopetech.com/en/1.5.7.3/
 *
 *  Source: https://github.com/iamtrep/hubitat/blob/main/drivers/sinope/Sinope_VA422xZB.groovy
 *
 *  Portions derived/inspired from:
 *    (sacua) Sinope drivers (https://github.com/sacua/SinopeDriverHubitat)
 *    (kkossev) Hubitat zigbee drivers (https://github.com/kkossev/Hubitat)
 *    (thebearmay) Hubitat zigbee drivers (https://github.com/thebearmay/hubitat)
 *
 * v0.0.1 Initial version
 * v0.0.2 Added IAS Zone enrollment to enable leak detection
 * v0.0.3 custom attribute for battery voltage, code cleanup
 * v0.0.4 Mesh-diagnostic route query + ZDP status text (removed in v0.0.5)
 * v0.0.5 Emit events via sendEvent directly from parse(); drop device-side mesh-diag commands
 * v0.0.6 Signed int16/int8 temperature decoding; configure() no longer runs on every hub restart
 * v0.0.7 Leak detection reacts to both IAS alarm bits; fix Level Control fall-through and abnormal-flow-duration default; dormant Flow Measurement (0x0404) decoding; cleanup
 * v0.0.8 Auto-reconfigure on code push (version check in parse())
 * v0.0.10 rateFromVolume drops to 0 when the device reports zero flow
 * v0.0.11 Re-arm poll chains on hub start; digital-command marker expires on its own
 * v0.0.12 Trace-log unhandled ZDO and ZHA global frames
 * v0.0.14 Zone status notifications in the short form no longer throw
 * v0.0.15 A valve report is digital only when it is the value a command asked for
 *
 */

import groovy.transform.Field
import groovy.transform.CompileStatic
import java.util.concurrent.ConcurrentHashMap
import hubitat.zigbee.clusters.iaszone.ZoneStatus

@Field static final String CODE_VERSION = "0.0.16"

// The values commands asked for, for the event type (shared block digital-type).
@Field static final ConcurrentHashMap<String, Map> DIGITAL_EXPECTED = new ConcurrentHashMap<>()


metadata {
    definition(
        name: "Sinope Water Valve (VA422xZB)",
        namespace: "iamtrep",
        author: "pj",
        description: "Zigbee water valve with optional flow sensor support",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/drivers/sinope/Sinope_VA422xZB.groovy"
    ) {
        capability "Configuration"
        capability "Initialize"
        capability "Refresh"

        capability "Valve"
        capability "LiquidFlowRate"  // when using the optional FS422x flow sensor
        capability "Battery"
        capability "PowerSource"
        capability "TemperatureMeasurement"
        capability "WaterSensor"

        attribute "volume", "number"  // no standard capability for volume measurement
        attribute "batteryAlarm", "enum", ["clear", "detected"]
        attribute "batteryVoltage", "number"

        // for development purposes - do not use
        attribute "rateFromVolume", "number"

        preferences {
            input(name: "prefPowerSourceSchedule", type: "number", title: "Power source poll rate (in minutes)", required: true, defaultValue: 5)
            input(name: "prefBatteryAlarmSchedule", type: "number", title: "Battery alarm state poll rate (in hours)", required: true, defaultValue: 1)
            input(name: "prefFlowSensorType", type: "enum", title: "Flow Sensor Configuration (FS422X)", options: ["off": "Disabled (default)", "3/4": "3/4 inch (FS4220)", "1": "1 inch (FS4221)"], defaultValue: "off", required: true, submitOnChange: true)
            if (prefFlowSensorType != "off") {
                input(name: "prefMinVolumeChange", type: "number", title: "Volume", description: "Minimum change (in mL) to trigger water volume auto reporting", defaultValue: 100, range: "0..1000")
                input(name: "prefMinRateChange", type: "number", title: "Flow Rate", description: "Minimum change (in mL/h) to trigger flow rate auto reporting", defaultValue: 1, range: "0..1000")
                input(name: "prefAbnormalFlowAction", type: "enum", title: "Abnormal Flow Action", options: ["off": "No action", "alert": "Send alert", "close": "Close valve and send alert"], defaultValue: "off", required: false)
                input(name: "prefAbnormalFlowDuration", type: "number", title: "Abnormal Flow Duration (s)", range: "900..86400", defaultValue: 3600)
            }
            input(name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true)
            input(name: "debugEnable", type: "bool", title: "Enable debug logging info", defaultValue: false, required: true, submitOnChange: true)
            if (debugEnable) {
                input(name: "traceEnable", type: "bool", title: "Enable trace logging info (for development purposes)", defaultValue: false)
            }
        }

        // VA4220ZB is the 3/4 inch valve
        fingerprint profileId: "0104", endpointId:"01", inClusters: "0000,0001,0003,0004,0005,0006,0008,0402,0500,0702,0B05,FF01", outClusters: "0003,0006,0019", manufacturer: "Sinope Technologies", model: "VA4220ZB", deviceJoinName: "Sinope Water Valve VA4220ZB"

        // VA4221ZB is the 1 inch valve (differs from VA4220ZB only in pipe diameter)
        fingerprint profileId: "0104", endpointId:"01", inClusters: "0000,0001,0003,0004,0005,0006,0008,0402,0500,0702,0B05,FF01", outClusters: "0003,0006,0019", manufacturer: "Sinope Technologies", model: "VA4221ZB", deviceJoinName: "Sinope Water Valve VA4221ZB"

    }
}

// Constants

// Battery pack is 4x Lithium AAA batteries - rated from 1.8V to 1.4V on small loads (https://data.energizer.com/pdfs/l92.pdf)
@Field static final float constBatteryVoltageMin = 4.0f * 1.4f
@Field static final float constBatteryVoltageMax = 4.0f * 1.8f
@Field static final Map constBatteryAlarmValues = [ "00000000": "clear", "0000000F": "detected"]  // 0x0F = a battery is missing

@Field static final Map constValveValues =  [ "00": "closed", "01": "open" ]

// High bit (0x80) signals battery backup present; those entries map to the same sources as 0x00-0x06.
@Field static final Map constPowerSources = ["00": "unknown", "01": "mains", "02": "mains", "03": "battery", "04": "dc", "05": "emergency", "06": "emergency",
                                             "80": "unknown", "81": "mains", "82": "mains", "83": "battery", "84": "dc", "85": "emergency", "86": "emergency" ]

@Field static final Map constAbnormalFlowActions = [ "0000": "off", "0001": "alert", "0003": "close", "off": "0000", "alert": "0001", "close": "0003"]

// Guards against divide-by-zero in the flow-rate computation.
@Field static final float constMinVolumeDiff = 0.0001f
@Field static final float constMinSampleTimeDiff = 0.0001f

// Driver installation

void installed() {
    initialize()
    configure()
}

void updated() {
    configure()
}

void uninstalled() {
    try {
        unschedule()
    }
    catch (e) {
        logError("unschedule() threw an exception ${e}")
    }
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    configure()
}

// Capabilities

void configure() {
    logTrace("configure()")

    state.codeVersion = CODE_VERSION
    // Left behind by the getNeighbors/getRoutes commands removed in June 2026.
    state.remove("neighborTable")
    state.remove("routeTable")

    try {
        unschedule()
    }
    catch (e) {
        logError("unschedule() threw an exception ${e}")
    }
    if (debugEnable || traceEnable) runIn(1800, "logsOff")

    List<String> cmds = []

    // Configure device attribute self-reporting
    cmds += zigbee.configureReporting(0x0000, 0x0007, DataType.ENUM8, 0, 7200)               // power source
    cmds += zigbee.configureReporting(0x0001, 0x0020, DataType.UINT8, 300, 3600)             // battery voltage
    cmds += zigbee.configureReporting(0x0001, 0x0021, DataType.UINT8, 300, 3600)             // battery level (device always returns 0)
    cmds += zigbee.configureReporting(0x0001, 0x003E, DataType.BITMAP32, 0, 7200)            // battery alarm states
    cmds += zigbee.configureReporting(0x0006, 0x0000, DataType.BOOLEAN, 0, 3600)             // valve state
    cmds += zigbee.configureReporting(0x0402, 0x0000, DataType.INT16, 0, 3600, 1)            // (device) temperature (in 1/100ths C)

    cmds += zigbee.configureReporting(0xFF01, 0x0200, DataType.BITMAP32, 3600, 7200, 1, [mfgCode: "0x119C"])      // status/alarm

    cmds += configureFlowSensor(prefFlowSensorType)

    sendZigbeeCommands(cmds)

    schedulePolls()
}

// Poll power source and battery alarm; the device's self-reporting for these is unreliable.
private void schedulePolls() {
    runIn((prefPowerSourceSchedule ?: 5) * 60, "requestPowerSourceReport", [overwrite: true, misfire: "ignore"])
    runIn((prefBatteryAlarmSchedule ?: 1) * 3600, "requestBatteryAlarmReport", [overwrite: true, misfire: "ignore"])
}

void initialize() {
    // configure() is intentionally not called here: reconfiguring the device on every
    // hub startup wastes radio bandwidth.
    logTrace("initialize()")

    clearDigital()
    state.remove("lastVolumeRecorded")
    state.remove("lastVolumeRecordedTime")
    state.remove("volumeSinceLastEvent")

    // One-shot runIn chains: a run that fell due while the hub was down is dropped, ending the chain
    schedulePolls()
    refresh()
}

void refresh() {
    List<String> cmds = []

    cmds += zigbee.readAttribute(0x0000, 0x0007) // power source
    cmds += zigbee.readAttribute(0x0001, 0x0020) // battery voltage
    cmds += zigbee.readAttribute(0x0001, 0x0021) // battery level (device always returns 0)
    cmds += zigbee.readAttribute(0x0001, 0x003E) // battery alarm state
    cmds += zigbee.readAttribute(0x0006, 0x0000) // valve state
    cmds += zigbee.readAttribute(0x0402, 0x0000) // (device) temperature

    if (isFlowSensorEnabled()) {
        cmds += zigbee.readAttribute(0x0702, 0x0000) // total volume delivered in mL
        cmds += zigbee.readAttribute(0x0702, 0x0400) // flow rate in mL/h
        //cmds += zigbee.readAttribute(0x0404, 0x0000) // dormant - reference-standard flow source, validate on-premise
    }

    sendZigbeeCommands(cmds)
}

void open() {
    List<String> cmds = []
    cmds += zigbee.command(0x0006, 0x01)
    expectDigital("valve", "open")
    sendZigbeeCommands(cmds)
}

void close() {
    List<String> cmds = []
    cmds += zigbee.command(0x0006, 0x00)
    expectDigital("valve", "closed")
    sendZigbeeCommands(cmds)
}

// Device Event Parsing

void parse(String description) {
    // configure() records the version, so a lost job is armed again by a later frame, at most once a minute
    if (state.codeVersion != CODE_VERSION && now() - ((state.reconfigArmedAt ?: 0L) as long) >= 60000L) {
        state.reconfigArmedAt = now()
        state.remove("switchTypeDigital")  // replaced by digitalUntil in 0.0.11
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
        logTrace("Unhandled ZHA global command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    } else if (description?.startsWith('enroll request')) {
        logRx "Received enroll request"
    } else if (description?.startsWith('zone status')  || description?.startsWith('zone report')) {
        logRx "Zone status: $description"
        parseIASMessage(description)
    } else {
        logWarn("Unhandled unknown command ($description): cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    }
}


private void parseIASMessage(String description) {
    // parseZoneStatus reads the short form 'zone status 0x0031' too; parseZoneStatusChange throws on it
    ZoneStatus zs = zigbee.parseZoneStatus(description)
    logRx("parseIASMessage zs = $zs")
    if (zs == null) return
    // Firmware variants signal a leak on either alarm bit (some report 0x31 / bit 0, others 0x32 / bit 1), so react to both.
    if (zs.isAlarm1Set() || zs.isAlarm2Set()) {
        sendEvent(name: "water", value: 'wet', descriptionText: "Flow sensor leak detection: detected")
    } else {
        sendEvent(name: "water", value: 'dry', descriptionText: "Flow sensor leak detection: clear")
    }
    if (zs.isBatterySet()) {
        sendEvent(name: "batteryAlarm", value : 'detected', descriptionText: "Battery alarm state: detected")
    } else {
        sendEvent(name: "batteryAlarm", value : 'clear', descriptionText: "Battery alarm state: clear")
    }
}


private void parseAttributeReport(Map descMap) {
    Map map = [:]

    switch (descMap.cluster) {
        case "0000":  // Basic cluster
            if (descMap.attrId == "0007") {
                map.name = "powerSource"
                map.value = getPowerSource(descMap.value)
                map.descriptionText = "Power source is ${map.value}"
            }
            break

        case "0001":  // Power configuration cluster
            switch (descMap.attrId) {
                case "0020":
                    map.name = "batteryVoltage"
                    map.value = getBatteryVoltage(descMap.value)
                    map.unit = "V"
                    map.descriptionText = "Battery voltage is ${map.value} ${map.unit}"
                    runIn(2,computeBatteryLevel) // update battery level from this report
                    break

                case "0021":
                    // Battery percentage remaining - device always reports 0, so battery % is derived from voltage instead.
                    break

                case "003E":
                    // Alarm states reported as a 32-bit bitfield:
                    // 0x00 = no alarm, 0x01 = low battery, 0x0F = a battery is missing
                    map.name = "batteryAlarm"
                    map.value = constBatteryAlarmValues[descMap.value]
                    if (map.value == null) {
                        logRx("Unknown battery alarm value ${descMap.value}")
                        map.value = Integer.parseInt(descMap.value, 16) > 0 ? "detected" : "clear"
                    }
                    map.descriptionText = "Battery alarm state is ${map.value}"
                    logTrace("Battery alarm raw attribute report is ${descMap.value}")
                    break

                default:
                    break
            }
            break

        case "0003": // Identify cluster
        case "0004": // Groups cluster
        case "0005": // Scenes cluster
            break

        case "0006": // On/Off cluster
            if (descMap.attrId == "0000") {
                map.name = "valve"
                map.value = constValveValues[descMap.value]
                // reportType runs on every report, so the read-back of a command that changed
                // nothing clears its record; only a change carries the type.
                boolean changed = (device.currentValue("valve") != map.value)
                String type = reportType("valve", map.value)
                if (changed) map.type = type
                map.descriptionText = changed ? "Valve was turned ${map.value} [${map.type}]" : "Valve is ${map.value}"
            }
            break

        case "0008": // Level Control cluster
            // Purpose on this device is unconfirmed; decoded as a 0-255 level scaled to a percentage.
            switch (descMap.attrId) {
                case "0000":
                    map.name = "level"
                    map.value = (descMap.value.toDouble() * 100.0 / 255.0).round()
                    map.unit = "%"
                    map.descriptionText = "Valve is ${map.value}% open"
                   break
                case "0011": // "On" level
                    break
            }
            break

        case "0402": // Temperature measurement cluster
            // Device temperature probe, not water temperature.
            if (descMap.attrId == "0000") {
                map.name = "temperature"
                map.value = getTemperature(descMap.value)
                map.unit = getTemperatureScale()
                map.descriptionText = "Temperature is ${map.value} ${map.unit}"
            }
            break

        case "0404": // Flow Measurement cluster
            // uint16 in 0.1 L/h. Dormant: logged only, not emitted as "rate", to avoid colliding
            // with the active 0x0702/0x0400 flow path.
            if (descMap.attrId == "0000") {
                logTrace("Flow Measurement 0x0404/0x0000 raw=${descMap.value} -> ${getFlowRateFromMeasurement(descMap.value)} LPM")
            }
            return

        case "0500": // IAS Zone cluster
            // Water leak detection.  The valve detects continuous flow over a (configurable) period of time as a leak.
            switch (descMap.attrId) {
                case "0000":
                    // IAS enroll response
                    boolean enrolled = descMap.value == "01"
                    logRx("IAS Zone cluster enrolled = $enrolled")
                    return

                case "0002":
                    // ZoneStatus bitmap. Leak is signalled on either alarm bit (firmware variants differ), so check both.
                    int zoneStatus = Integer.parseInt(descMap.value, 16)
                    map.name = "water"
                    map.value = (zoneStatus & 0x0003) != 0 ? "wet" : "dry"
                    map.descriptionText = "Flow sensor leak detection: ${map.value == 'wet' ? 'detected' : 'clear'}"
                    break

                default:
                    break
            }
            break

        case "0702": // Metering cluster
            switch (descMap.attrId) {
                case "0000":
                    map.name = "volume"
                    map.value = getVolume(descMap.value)
                    map.unit = "L"
                    map.descriptionText = "Cumulative water volume delivered is ${map.value} ${map.unit}"
                    computeFlowRate(descMap.value)
                    break

                case "0400":
                    map.name = "rate"
                    map.value = getFlowRate(descMap.value)
                    if (map.value > 0) {
                        map.isStateChange = true  // force a state change on flow so subscribed rules re-trigger
                    } else {
                        // otherwise rateFromVolume holds its last average until the next volume report (up to 30 min)
                        sendEvent(name: "rateFromVolume", value: 0, unit: "LPM", descriptionText: "Water flow rate avg reset on zero flow report")
                    }
                    map.unit = "LPM"
                    map.descriptionText = "Water flow rate is ${map.value} ${map.unit}"
                    break

                default:
                    break
            }
            break

        case "0B05": // Diagnostics cluster
            break

        case "FF01": // Manufacturer-specific cluster
            switch (descMap.attrId) {
                case "0200": // status/alert
                case "0230": // alarm flow threshold
                case "0231": // alarm options
                case "0241": // valve countdown
                case "0250": // power source
                case "0251": // emergency power source
                case "0252": // abnormal flow duration
                case "0253": // abnormal flow action
                    logRx("Manufacturer specific attribute report: ${descMap}")
                    break

                case "0240":
                    logRx("Pipe diameter attribute - ${descMap}")
                    break

                default:
                    logRx("Unknown manufacturer specific attribute report: ${descMap}")
                    break
            }
            return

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

void computeBatteryLevel() {
    Integer computedLevel = getBatteryLevelFromVoltage()
    String eventDescriptionText = "Battery percentage remaining is ${computedLevel} %"
    sendEvent(name: "battery", value: computedLevel, unit: "%", descriptionText: eventDescriptionText)
    logInfo(eventDescriptionText)
}

void computeFlowRate(String volumeAttr) {
    BigInteger volumeDiff = 0
    long sampleTimeDiff = 0
    long sampleTimeNow = new Date().time

    BigInteger currentVolume = new BigInteger(volumeAttr, 16)
    if (state.lastVolumeRecorded) {
        volumeDiff = currentVolume - (state.lastVolumeRecorded as BigInteger)
    }
    state.volumeSinceLastEvent = volumeDiff

    // Compute flow
    float computedFlowRate = 0f
    if (volumeDiff > constMinVolumeDiff) {
        if (state.lastVolumeRecordedTime) {
            sampleTimeDiff = (sampleTimeNow - (state.lastVolumeRecordedTime as long))
        }

        if (sampleTimeDiff > constMinSampleTimeDiff) {
            // volumeDiff (mL) over sampleTimeDiff (ms) -> LPM, 2 decimal places
            computedFlowRate = Math.round(100 * (volumeDiff.floatValue() * 60f) / sampleTimeDiff) / 100f
        } else {
            logRx("positive but instantaneous volume change ?!?")
            return
        }
    }

    String eventDescriptionText = "Water flow rate avg since last volume event is ${computedFlowRate} LPM"
    sendEvent(name: "rateFromVolume", value: computedFlowRate, unit: "LPM", descriptionText: eventDescriptionText)
    logInfo(eventDescriptionText)

    state.lastVolumeRecorded = currentVolume
    state.lastVolumeRecordedTime = sampleTimeNow
}

// Scheduled callbacks

private void autoConfigure() {
    logVer "Detected driver version change"
    configure()
}

void requestPowerSourceReport() {
    List<String> cmds = []
    cmds += zigbee.readAttribute(0x0000, 0x0007)
    sendZigbeeCommands(cmds)
    runIn((prefPowerSourceSchedule ?: 5) * 60, "requestPowerSourceReport", [overwrite: true, misfire: "ignore"])
}

void requestBatteryAlarmReport() {
    List<String> cmds = []
    cmds += zigbee.readAttribute(0x0001, 0x003E)
    sendZigbeeCommands(cmds)
    runIn((prefBatteryAlarmSchedule ?: 1) * 3600, "requestBatteryAlarmReport", [overwrite: true, misfire: "ignore"])
}

// Private methods

private void sendZigbeeCommands(List cmds) {
    hubitat.device.HubMultiAction hubAction = new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE)
    sendHubCommand(hubAction)
}

private String getPowerSource(String value) {
    if (value == null) {
        return "unknown"
    }
    String source = constPowerSources[value]
    return source ? source : "unknown"
}

@CompileStatic
private Double getFlowRate(String value) {
    if (value == null) {
        return null
    }
    // Device reports mL/h; capability unit is LPM.
    return Math.round(100.0d * Integer.parseInt(value, 16) / (60.0d * 1000.0d)) / 100.0d
}

@CompileStatic
private Double getFlowRateFromMeasurement(String value) {
    if (value == null) {
        return null
    }
    // Flow Measurement cluster reports uint16 in 0.1 L/h. Capability unit is LPM: (raw / 10) / 60.
    return Math.round(100.0d * Integer.parseInt(value, 16) / 600.0d) / 100.0d
}

@CompileStatic
private Double getBatteryVoltage(String value) {
    if (value == null) {
        return null
    }
    // Capability units are V, device reports in tenths of V
    return Integer.parseInt(value, 16) / 10.0d
}

private Integer getBatteryLevelFromVoltage() {
    BigDecimal voltage = device.currentValue("batteryVoltage") as BigDecimal
    if (voltage == null || voltage <= constBatteryVoltageMin) {
        return 0
    }

    int output = (100 * (voltage - constBatteryVoltageMin) / (constBatteryVoltageMax - constBatteryVoltageMin)) as int
    return output < 100 ? output : 100
}

@CompileStatic
private Double getVolume(String value) {
    if (value == null) {
        return null
    }
    // Device reports in mL, capability is in L
    BigInteger volumeMl = new BigInteger(value, 16)
    return volumeMl.doubleValue() / 1000.0
}

private Double getTemperature(String value) {
    if (value == null) {
        return null
    }
    // Temperature is hundredths of a degree C, signed int16.
    double celsius = hexToSignedInt16(value) / 100.0d
    if (getTemperatureScale() == "C") {
        return celsius
    } else {
        return Math.round(celsiusToFahrenheit(celsius)) as Double
    }
}

@CompileStatic
private static int hexToSignedInt16(String hex) {
    int v = Integer.parseInt(hex, 16)
    return v > 0x7FFF ? v - 0x10000 : v
}

private boolean isFlowSensorEnabled() {
    return prefFlowSensorType != "off"
}


// Flow sensor configuration as byte arrays.
//
// Encoding 0x48 = Array
//
// 200C00C21100008877000001000000
// 20 = array element type uint8
//   0C00 be = 00 0C le = length of array is 12
//       C2110000 be = 000011C2 le = 4546
//               88770000 be = 00007788 le = 30600
//                       01000000 be = 00000001 le = 1
//
// 200C009F2600004C55010001000000
// 20 = array element type uint8
//   0C00 be = 00 0C le = length of array is 12
//       9F260000 be = 0000269F le = 9887
//               4C550100 be = 1050C504 le = 87372
//                       01000000 be = 00000001 le = 1
//
@Field static final Map constFlowSensorConfigs = ["3/4" : "200C00C21100008877000001000000", //  [ "multiplier": 4546, "offset": 30600, "divisor" : 1 ]
                                                    "1" : "200C009F2600004C55010001000000", //  [ "multiplier": 9887, "offset": 87372, "divisor" : 1 ]
                                                  "off" : "200C00000000000000000001000000"] //  [ "multiplier": 0,    "offset": 0,     "divisor" : 1 ]


private List<String> configureFlowSensor(String flowSensorDiameter) {
    List<String> cmds = []

    // Support for FS422x (if attached)
    String flowSensorConfigMsg = constFlowSensorConfigs[flowSensorDiameter]
    if (flowSensorConfigMsg == null) {
        logError("Invalid Flow Sensor selection - ${flowSensorDiameter}")
        return cmds
    }

    List<String> configCmd = zigbee.writeAttribute(0xFF01, 0x0240, DataType.ARRAY, flowSensorConfigMsg, [mfgCode: "0x119C"])
    cmds += configCmd

    if (flowSensorDiameter != "off") {
        // Read volume and flow rate directly from the device.
        cmds += zigbee.configureReporting(0x0702, 0x0000, DataType.UINT48, 0, 1800, (int) (prefMinVolumeChange ?: 100)) // volume delivered (in ml)
        cmds += zigbee.configureReporting(0x0702, 0x0400, DataType.INT24, 5, 300, (int) (prefMinRateChange ?: 1))     // flow rate in mL/h
        //cmds += zigbee.configureReporting(0x0404, 0x0000, DataType.UINT16, 30, 600, 1) // dormant - reference-standard flow source, validate on-premise

        // Abnormal flow detection setup
        cmds += zigbee.writeAttribute(0xFF01, 0x0252, DataType.UINT32, (int) (prefAbnormalFlowDuration ?: 3600), [mfgCode: "0x119C"])
        cmds += zigbee.writeAttribute(0xFF01, 0x0253, DataType.BITMAP16, zigbee.swapOctets(constAbnormalFlowActions[prefAbnormalFlowAction ?: "off"]), [mfgCode: "0x119C"])

        // IAS zone setup for water leak detection
        cmds += zigbee.enrollResponse()
        cmds += zigbee.readAttribute(0x0500, 0x0000)
    }

    return cmds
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
