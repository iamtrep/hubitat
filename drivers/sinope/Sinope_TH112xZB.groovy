/*
 *  Sinope TH112xZB Line-Voltage Thermostat Device Driver for Hubitat
 *
 *  Copyright (c) 2025-2026 PJ
 *
 *
 *  Code derived from Sinope's SmartThing thermostat for their Zigbee protocol requirements, from the driver of erilaj and from the TH13X0ZB driver
 *  Source: https://github.com/sacua/SinopeDriverHubitat/blob/main/drivers/TH112xZB_Sinope_Hubitat.groovy
 *  Source: https://github.com/erilaj/hubitat/blob/main/drivers/Sinope/erilaj-Sinope-TH1300ZB.groovy
 *
 *  SPDX-License-Identifier: Apache-2.0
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
 * v0.0.1 - Initial version
 * v0.0.2 - Drop voltage and current: the thermostat stores a fixed voltage and derives current from power
 * v0.0.3 - Report an unchanged setpoint hourly, not every 5 minutes: a change still reports at once
 * v0.0.5 - Report power at most every 30 s and on a 100 W change, not every 10 s on 5 W
 * v0.0.6 - Report a mode change made on the thermostat; report energy at most every 30 minutes
 * v0.0.7 - Backlight modes named Always on, Bedroom and On demand, and the command saves the preference; drop the outdoor temperature switch
 *
 */

import groovy.transform.Field
import groovy.transform.CompileStatic
import java.math.RoundingMode

@Field static final String CODE_VERSION = "0.0.8"

@Field static final List<String> SUPPORTED_THERMOSTAT_MODES     = ['"off"', '"heat"']
@Field static final List<String> SUPPORTED_THERMOSTAT_FAN_MODES = ['"auto"']

metadata
{
    definition(
        name: 'Sinope Thermostat (TH112xZB)',
        namespace: 'iamtrep',
        author: 'pj',
        description: 'Sinope Zigbee Line-Voltage Thermostat (TH1123ZB, TH1124ZB and their G2 versions)',
        singleThreaded: true,
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/drivers/sinope/Sinope_TH112xZB.groovy"
    ) {
        capability 'Actuator'
        capability 'Configuration'
        capability 'Initialize'
        capability 'Refresh'
        capability 'PowerMeter'
        capability 'EnergyMeter'
        capability 'TemperatureMeasurement'
        capability 'Thermostat'

        attribute 'outdoorTemperature', 'number'

        attribute 'keypad', 'enum', ['locked', 'unlocked']

        attribute 'heatingDemand', 'number'
        attribute 'maxPower', 'number'
        attribute 'connectedLoad', 'number'

        command 'setClockTime'
        command 'setKeypadLockoutMode', [ [name: "lockoutMode*",
                                           type: "ENUM",
                                           description: "Lock/unlock the thermostat's keypad",
                                           constraints:["lock","unlock"]] ]
        command 'setDynamicRatingMode', [ [name: "drMode*",
                                           type: "ENUM",
                                           description: "Control the flashing DR icon on the thermostat display",
                                           constraints:["on","off"]] ]
        command 'setBacklightMode', [ [name: "backlightMode*",
                                       type: "ENUM",
                                       description: "Sets and saves the Display backlight preference. Always on: G2 models dim in the dark, older models stay at full brightness. Bedroom: off in the dark on G2 models; older models have no such mode and are set to On demand. On demand: brightens when a button is pressed",
                                       constraints:["Always on","Bedroom","On demand"]] ]
        command 'setOutdoorTemperature', [ [name: "outdoorTemperature*",
                                            type: "NUMBER",
                                            description: "Outdoor temperature in ${getTemperatureScale()}"]]

        fingerprint profileId: '0104', endpointId: '01', inClusters: '0000,0003,0004,0005,0201,0204,0402,0702,0B04,0B05,FF01', outClusters: '000A,FF01,0019', manufacturer: 'Sinope Technologies', model: 'TH1123ZB', deviceJoinName: 'Sinope Thermostat TH1123ZB'
        fingerprint profileId: '0104', endpointId: '01', inClusters: '0000,0003,0004,0005,0201,0204,0402,0702,0B04,0B05,FF01', outClusters: '000A,FF01,0019', manufacturer: 'Sinope Technologies', model: 'TH1124ZB', deviceJoinName: 'Sinope Thermostat TH1124ZB'
        fingerprint profileId: '0104', endpointId: '01', inClusters: '0000,0003,0004,0005,0201,0204,0402,0702,0B04,0B05,FF01', outClusters: '0003,000A,0019', manufacturer: 'Sinope Technologies', model: 'TH1123ZB-G2', deviceJoinName: 'Sinope Thermostat TH1123ZB-G2'
        fingerprint profileId: '0104', endpointId: '01', inClusters: '0000,0003,0004,0005,0201,0204,0402,0702,0B04,0B05,FF01', outClusters: '0003,000A,0019', manufacturer: 'Sinope Technologies', model: 'TH1124ZB-G2', deviceJoinName: 'Sinope Thermostat TH1124ZB-G2'
    }

    preferences {
        input name: 'prefBacklightMode', type: 'enum', title: 'Display backlight', description: backlightHelp(), options: isG2Model() ? ['Always on', 'Bedroom', 'On demand'] : ['Always on', 'On demand'], defaultValue: 'Always on', required: true
        input name: 'prefSecondTempDisplay', type: 'enum', title: 'Secondary Temp. Display', options:['auto': 'Auto (default)', 'setpoint': 'Setpoint', 'outdoor': 'Outdoor'], defaultValue: 'auto', required: true
        input name: 'prefTimeFormatParam', type: 'enum', title: 'Time Format', options:['24h', '12h AM/PM'], defaultValue: '24h', multiple: false, required: true
        input name: 'prefMinHeatingSetpoint', type: 'number', title: 'Min heat setpoint (5C to 30C / 41F to 86F)', description: 'Clamps the lowest heat setpoint the device will accept.', range: '5..86', required: false
        input name: 'prefMaxHeatingSetpoint', type: 'number', title: 'Max heat setpoint (5C to 30C / 41F to 86F)', description: 'Clamps the highest heat setpoint the device will accept.', range: '5..86', required: false
        input name: 'prefCycleLength', type: 'enum', title: 'Heating cycle length', options: ['short': 'Short (15s)', 'long': 'Long (15 min, fan heaters)'], required: false
        input name: 'prefDynamicRatingPI', type: 'enum', title: 'Limit PI heating', description: 'Limit PI heating when DR Icon is on', options:[255: '100 (default)', 75: '75', 50: '50', 25: '25'], defaultValue: '255', required: true

        input name: 'prefMinTempChange', type: 'number', title: 'Temperature change', description: 'Minumum change of temperature reading to trigger report in Celsius/100, 5..50', range: '5..50', defaultValue: 50
        input name: 'prefMinPIChange', type: 'number', title: 'Heating change', description: 'Minimum change in the PI heating in % to trigger power and PI heating reporting, 1..25', range: '1..25', defaultValue: 5
        input name: 'prefMinEnergyChange', type: 'number', title: 'Energy increment', description: 'Minimum increment of the energy meter in Wh to trigger energy reporting, 10..', range: '10..', defaultValue: 10
        input name: 'txtEnable',   type: 'bool', title: 'Enable info logging', defaultValue: true
        input name: 'debugEnable', type: 'bool', title: 'Enable debug level logging', defaultValue: false, submitOnChange: true
        if (debugEnable) {
            input name: 'traceEnable', type: 'bool', title: 'Enable trace level logging', description: 'For driver development', defaultValue: false
        }
    }
}

// Names from Neviweb; claudegel's code has "bedroom" for the G2's third mode.
// First generation, as seen on the screen: 0 off until a button press turns it on, 1 on. Full brightness either way.
@Field static final Map<String, Integer> constBacklightModes = [ 'On demand': 0x0, 'Always on': 0x1 ]
// G2, as seen on the screen. Lights on: 0 dim until a button press brightens it, 1 and 2 bright.
// In the dark: 0 and 1 dim, pressed or not; 2 off until a button press turns it on, dim.
@Field static final Map<String, Integer> constBacklightModesG2 = [ 'On demand': 0x0, 'Always on': 0x1, 'Bedroom': 0x2 ]
@Field static final Map constSecondTempDisplayModes =  [ 0x0 : 'auto', 0x01: 'setpoint', 0x02: 'outdoor',
                                                        'auto': 0x0, 'setpoint': 0x1, 'outdoor': 0x2 ]
@Field static final Map constThermostatCycles = [ 'short': 0x000F, 'long': 0x0384,
                                                 0x000F: 'short', 0x0384: 'long']

@Field static final Map constThermostatModes = [ '00': 'off', '04': 'heat' ]

@Field static final Map constKeypadLockoutMap = [ '00': 'unlocked', '01': 'locked' ]

// Electrical Measurement power scale attributes (0x0B04): the value is raw * multiplier / divisor.
// Voltage and current are not exposed: the voltage is a fixed per-unit value, and current is power over that voltage.
@Field static final Map constElectricalScaleAttrs = [ 0x0604: 'acPowerMultiplier', 0x0605: 'acPowerDivisor' ]


//-- Capabilities -----------------------------------------------------------------------------------------

void configure() {
    logCfg('configure()')
    state.version = CODE_VERSION  // installed()/updated() route here; keep parse() from re-firing configure()

    // Set unused default values
    sendEvent(name: 'coolingSetpoint', value:getTemperature('0BB8')) // 0x0BB8 =  30 Celsius
    sendEvent(name: 'thermostatFanMode', value:'auto') // We dont have a fan, so auto it is
    sendEvent(name: 'supportedThermostatFanModes', value: SUPPORTED_THERMOSTAT_FAN_MODES)
    sendEvent(name: 'supportedThermostatModes',    value: SUPPORTED_THERMOSTAT_MODES)

    unschedule()
    // unschedule() also cancels a setpoint still in its 500 ms debounce; re-arm it so the command isn't lost.
    if (state.setPointPending) runInMillis(500, 'applyHeatingSetpoint', [misfire: "ignore"])

    // Left by 0.0.1, which exposed them
    device.deleteCurrentState('voltage')
    device.deleteCurrentState('amperage')
    ['acVoltageMultiplier', 'acVoltageDivisor', 'acCurrentMultiplier', 'acCurrentDivisor'].each { state.remove(it) }

    runIn(10, 'refreshClockTime')
    runIn(120, 'refreshMaxPower')  // after the scale read below, which waits behind the reporting setup

    // A G2 holds at most 8 reporting entries (Z2M) and refuses more with INSUFFICIENT_SPACE (0x89). Entries set by an earlier
    // version or another driver stay and count, so these 7 may not all fit; parse() warns about a refused one.
    List<String> cmds = []
    cmds += zigbee.configureReporting(0x0201, 0x0000, 0x29, 30, 580, (int) (prefMinTempChange ?: 50))   // local temperature
    cmds += zigbee.configureReporting(0x0201, 0x0008, 0x20, 59, 590, (int) (prefMinPIChange ?: 5))      // PI heating demand
    cmds += zigbee.configureReporting(0x0201, 0x0012, 0x29, 15, 3600, 40)                                // occupied heating setpoint
    cmds += zigbee.configureReporting(0x0201, 0x001C, 0x30, 1, 3600)                                    // system mode
    // The first generation refuses to report the keypad lockout (UNREPORTABLE_ATTRIBUTE); refresh() reads it
    if (isG2Model()) cmds += zigbee.configureReporting(0x0204, 0x0001, 0x30, 1, 0)                      // keypad lockout (change-of-value only, 1s debounce)
    // Energy is a running total, so a report every 30 minutes loses nothing
    cmds += zigbee.configureReporting(0x0702, 0x0000, 0x25, 1800, 3600, (int) (prefMinEnergyChange ?: 10)) // Energy reading
    // 30 s / 100 W as other Hubitat TH112x drivers use: at 5 W a load whose reading moves in 10 W steps reported every step,
    // and energy has its own reports
    cmds += zigbee.configureReporting(0x0B04, 0x050B, 0x29, 30, 600, 100)                               // measured active power (W)

    // Power scale: configure() can run without refresh() (driver change, code push), and power waits for it
    cmds += zigbee.readAttribute(0x0B04, constElectricalScaleAttrs.keySet() as List<Integer>)
    cmds += zigbee.readAttribute(0xFF01, 0x0003, [mfgCode: '0x119C'])  // firmware number
    cmds += zigbee.readAttribute(0xFF01, 0x0004, [mfgCode: '0x119C'])  // firmware version

    // Configure displayed scale
    if (getTemperatureScale() == 'C') {
        cmds += zigbee.writeAttribute(0x0204, 0x0000, 0x30, 0)    // Wr °C on thermostat display
    } else {
        cmds += zigbee.writeAttribute(0x0204, 0x0000, 0x30, 1)    // Wr °F on thermostat display
    }

    // Configure display mode
    renameSavedBacklightMode()
    runIn(1, 'applyBacklightMode')

    // Configure secondary display
    runIn(1, 'setSecondTempDisplay')

    //Configure Clock Format
    if (prefTimeFormatParam == '12h AM/PM') { //12h AM/PM "24h"
        logCfg('Set to 12h AM/PM')
        cmds += zigbee.writeAttribute(0xFF01, 0x0114, 0x30, 0x0001, [mfgCode: '0x119C'])
    } else { //24h
        logCfg('Set to 24h')
        cmds += zigbee.writeAttribute(0xFF01, 0x0114, 0x30, 0x0000, [mfgCode: '0x119C'])
    }

    // Outdoor temperature expiry: 3 hours. What the second line shows is prefSecondTempDisplay's choice alone.
    cmds += zigbee.writeAttribute(0xFF01, 0x0011, 0x21, 10800, [mfgCode: '0x119C'])
    device.removeSetting('prefDisplayOutdoorTemp')  // the switch earlier versions had for it

    if (prefMinHeatingSetpoint) {
        cmds += zigbee.writeAttribute(0x0201, 0x0015, 0x29, setpointLimitCelsius100(prefMinHeatingSetpoint as BigDecimal))
    }
    if (prefMaxHeatingSetpoint) {
        cmds += zigbee.writeAttribute(0x0201, 0x0016, 0x29, setpointLimitCelsius100(prefMaxHeatingSetpoint as BigDecimal))
    }

    if (prefCycleLength) {
        Integer cycleAttr = constThermostatCycles[prefCycleLength] as Integer
        if (cycleAttr != null) {
            cmds += zigbee.writeAttribute(0x0201, 0x0401, 0x21, cycleAttr, [mfgCode: '0x119C'])
        }
    }

    if (debugEnable || traceEnable) {
        runIn(1800, 'logsOff')
    }

    sendZigbeeCommands(cmds) // Submit zigbee commands
}

void refresh() {
    logCmd('refresh()')

    List<String> cmds = []
    cmds += zigbee.readAttribute(0x0201, 0x0000)    // Read Local Temperature
    cmds += zigbee.readAttribute(0x0201, 0x0008)    // Read PI Heating State
    cmds += zigbee.readAttribute(0x0201, 0x0012)    // Read Heat Setpoint
    cmds += zigbee.readAttribute(0x0201, 0x001C)    // Read System Mode
    cmds += zigbee.readAttribute(0x0204, 0x0000)    // Read Temperature Display Mode
    cmds += zigbee.readAttribute(0x0204, 0x0001)    // Read Keypad Lockout
    cmds += zigbee.readAttribute(0x0702, 0x0000)    // Read energy delivered
    if (state.acPowerDivisor == null) {
        cmds += zigbee.readAttribute(0x0B04, constElectricalScaleAttrs.keySet() as List<Integer>)
    }
    cmds += zigbee.readAttribute(0x0B04, 0x050D)    // Read highest power delivered
    cmds += zigbee.readAttribute(0x0B04, 0x050B)    // Read thermostat Active power
    cmds += zigbee.readAttribute(0xFF01, 0x0119, [mfgCode: '0x119C'])    // Read connected load

    sendZigbeeCommands(cmds) // Submit zigbee commands
}

void installed() {
    logCfg('installed()')
    configure()
    refresh()
}

void initialize() {
    // refresh() not configure() — Zigbee reconfigure on every hub startup wastes radio bandwidth
    logCfg('initialize()')
    refresh()
    // One-shot runIn chains: a run that fell due while the hub was down is dropped, ending the chain
    runIn(10, 'refreshClockTime')
    runIn(12, 'refreshMaxPower')
}

void updated() {
    logCfg('updated()')

    if (!state.updatedLastRanAt || now() >= state.updatedLastRanAt + 5000) {
        state.updatedLastRanAt = now()
        configure()
        refresh()
    }
}

void uninstalled() {
    logCfg('uninstalled()')
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    configure()
}


void heat() {
    logCmd('heat(): mode set')

    List<String> cmds = []
    cmds += zigbee.writeAttribute(0x0201, 0x001C, 0x30, 04)
    cmds += zigbee.readAttribute(0x0201, 0x001C)

    sendZigbeeCommands(cmds)
}

void off() {
    logCmd('off(): mode set')

    List<String> cmds = []
    cmds += zigbee.writeAttribute(0x0201, 0x001C, 0x30, 0)
    cmds += zigbee.readAttribute(0x0201, 0x001C)

    sendZigbeeCommands(cmds)
}

void auto() {
    logWarn('auto(): mode is not available for this device. => Defaulting to heat mode instead.')
    heat()
}

void cool() {
    logWarn('cool(): mode is not available for this device. => Defaulting to heat mode instead.')
    heat()
}

void emergencyHeat() {
    logWarn('emergencyHeat(): mode is not available for this device. => Defaulting to heat mode instead.')
    heat()
}

void fanAuto() {
    logWarn('fanAuto(): mode is not available for this device')
}

void fanCirculate() {
    logWarn('fanCirculate(): mode is not available for this device')
}

void fanOn() {
    logWarn('fanOn(): mode is not available for this device')
}

void setCoolingSetpoint(BigDecimal degrees) {
    logWarn("setCoolingSetpoint(${degrees}): is not available for this device")
}

void setHeatingSetpoint(BigDecimal preciseDegrees) {
    if (preciseDegrees != null) {
        unschedule('applyHeatingSetpoint')
        state.setPoint = preciseDegrees
        state.setPointPending = true
        runInMillis(500, 'applyHeatingSetpoint', [misfire: "ignore"])
    }
}

private void applyHeatingSetpoint() {
    state.remove('setPointPending')
    if (state.setPoint != device.currentValue('heatingSetpoint')) {
        String temperatureScale = getTemperatureScale()
        BigDecimal degrees = state.setPoint as BigDecimal

        logCmd("setHeatingSetpoint(${degrees}:${temperatureScale})")
        state.lastDigitalSetpointAt = now()

        Float celsius = (temperatureScale == 'C') ? degrees.floatValue() : (fahrenheitToCelsius(degrees) as Float).round(2)
        int celsius100 = Math.round(celsius * 100)

        // Chained readAttribute forces a Read Response on no-op writes
        // (same setpoint) — otherwise the command-retry watchdog times out.
        List<String> cmds = []
        cmds += zigbee.writeAttribute(0x0201, 0x0012, 0x29, celsius100)
        cmds += zigbee.readAttribute(0x0201, 0x0012)
        sendZigbeeCommands(cmds)
    }
}

void setThermostatFanMode(String fanmode) {
    logWarn("setThermostatFanMode(${fanmode}): is not available for this device")
}

void setThermostatMode(String value) {
    logCmd("setThermostatMode(${value})")

    switch (value) {
        case 'heat':
        case 'emergency heat':
        case 'auto':
        case 'cool':
            heat()
            break

        case 'off':
            off()
            break
    }
}


// Zigbee message parsing

void parse(String description) {
    // configure() records the version, so a lost job is armed again by a later frame, at most once a minute
    if (state.version != CODE_VERSION && now() - ((state.reconfigArmedAt ?: 0L) as long) >= 60000L) {
        logVer("new version: ${CODE_VERSION} (was: ${state.version})")
        state.reconfigArmedAt = now()
        runInMillis(1, 'configure', [misfire: "ignore"])
    }

    Map descMap = zigbee.parseDescriptionAsMap(description)
    logTrace("parse() - description = ${descMap}")

    if (descMap.attrId != null) {
        // device attribute report
        parseAttributeReport(descMap)
        descMap.additionalAttrs?.each { add ->
            add.cluster = descMap.cluster
            add.clusterInt = descMap.clusterInt
            parseAttributeReport(add)
        }
    } else if (descMap.profileId == "0000") {
        // ZigBee Device Object (ZDO) command
        logTrace("Unhandled ZDO command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    } else if (descMap.profileId == "0104" && descMap.clusterId != null) {
        // ZigBee Home Automation (ZHA) global command
        if (descMap.command == '07') warnRefusedReport(descMap)
        logTrace("Unhandled ZHA global command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    } else if (description?.startsWith('enroll request')) {
        logRx "Received enroll request"
    } else if (description?.startsWith('zone status')  || description?.startsWith('zone report')) {
        logRx "Zone status: $description"
    } else {
        logWarn("Unhandled unknown command ($description): cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    }
}

// Configure Reporting Response: 00 when all were accepted, else status, direction and attribute (low byte first) of each refused one
private void warnRefusedReport(Map descMap) {
    List<String> data = descMap.data
    if (!data || data[0] == '00') return
    String attribute = data.size() >= 4 ? "${data[3]}${data[2]}" : 'unknown'
    boolean full = data[0] == '89'
    logWarn("the thermostat refused to report cluster ${descMap.clusterId} attribute ${attribute} (status ${data[0]}${full ? ', its reporting list is full' : ''})" +
            (full ? '. To clear the list, factory reset the thermostat and pair it again, without removing it from the hub' : ''))
}

private void parseAttributeReport(Map descMap) {
    Map map = [:]

    logTrace("Parsing attribute report: cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")

    // Main switch over all available cluster IDs inClusters: '0000,0003,0004,0005,0201,0204,0402,0702,0B04,0B05,FF01'
    //
    switch (descMap.clusterInt) {
        case 0x0000: // Basic cluster
        case 0x0003: // Identify cluster
        case 0x0004: // Groups cluster
        case 0x0005: // Scenes cluster
            break

        case 0x0201: // Thermostat cluster
            switch (descMap.attrInt) {
                case 0x0000:
                    if (isSensorError(descMap.value)) {
                        logWarn("Sensor error on cluster ${descMap.cluster}")
                        break
                    }
                    map.name = 'temperature'
                    map.value = getTemperature(descMap.value)
                    map.unit = getTemperatureScale()
                    map.descriptionText = "Temperature of ${device.displayName} is at ${map.value}${map.unit}"
                    break

                case 0x0008:
                    map.name = 'thermostatOperatingState'
                    map.value = getHeatingDemand(descMap.value)
                    map.descriptionText = "${device.displayName} is at ${map.value}% heating demand"
                    sendEvent(name: 'heatingDemand', value: map.value, unit: '%', descriptionText: "${device.displayName} is heating at ${map.value}% of its capacity")
                    map.value = (map.value < 5) ? 'idle' : 'heating'
                    break

                case 0x0012:
                    if (isSensorError(descMap.value)) {
                        logWarn("Invalid heating setpoint: ${descMap.value}")
                        break
                    }
                    map.name = 'heatingSetpoint'
                    map.value = getTemperature(descMap.value)
                    map.unit = getTemperatureScale()
                    // 5s digital window — chained write+read produces two echoes
                    long sincedigital = now() - ((state.lastDigitalSetpointAt ?: 0L) as long)
                    map.type = (sincedigital < 5000L) ? 'digital' : 'physical'
                    map.descriptionText = "${device.displayName} heating setpoint is ${map.value}${map.unit} [${map.type}]"
                    sendEvent(name: 'thermostatSetpoint', value: map.value, unit: getTemperatureScale()) // For interoperability with SharpTools
                    break

                case 0x001C:
                    String mode = constThermostatModes[descMap.value]
                    if (mode == null) {
                        logWarn("Unknown system mode: ${descMap.value}")
                        break
                    }
                    map.name = 'thermostatMode'
                    map.value = mode
                    map.descriptionText = "${device.displayName} mode is set to ${map.value}"
                    break

                case 0x0401: // thermostat cycle
                    String cycleLabel = constThermostatCycles[Integer.parseInt(descMap.value, 16)]
                    logTrace("Thermostat cycle length is ${cycleLabel}")
                    if (cycleLabel != null) {
                        device.updateSetting('prefCycleLength', [value: cycleLabel, type: 'enum'])
                    }
                    break

                case 0x0402: // display backlight echo: the preference decides, so it is not updated from here
                    logTrace("Display backlight echo: ${descMap.value}")
                    break

                default:
                    logTrace("Unhandled thermostat cluster attribute report - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
                    break
            }
            break

        case 0x0204: // thermostat user interface config
            switch (descMap.attrInt) {
                case 0x0000: // temperature display mode echo — no event, no setting drift to sync
                    logTrace("Temperature display mode echo: ${descMap.value}")
                    break
                case 0x0001:
                    String keypad = constKeypadLockoutMap[descMap.value]
                    if (keypad == null) {
                        logWarn("Unknown keypad lockout mode: ${descMap.value}")
                        break
                    }
                    map.name = 'keypad'
                    map.value = keypad
                    map.descriptionText = "${device.displayName} is ${map.value}"
                    break
                default:
                    logTrace("Unhandled thermostat UI cluster attribute - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
                    break
            }
            break

        case 0x0402: // Temperature measurement cluster — same sensor as 0x0201/0x0000, which carries the event
            logTrace("Temperature measurement echo: ${descMap.value}")
            break

        case 0x0702: // Metering cluster
            if (descMap.attrInt == 0x0000) {
                map.name = 'energy'
                map.value = getEnergy(descMap.value)
                map.unit = "kWh"
                map.descriptionText = "${device.displayName} cumulative energy consumed is ${map.value} ${map.unit}"
            }
            break

        case 0x0B04: // Electrical cluster
            String scaleKey = constElectricalScaleAttrs[descMap.attrInt]
            if (scaleKey != null) {
                int scale = Integer.parseInt(descMap.value, 16)
                logTrace("Electrical ${scaleKey} is ${scale}")
                if (scale > 0) {
                    state[scaleKey] = scale
                }
                break
            }
            switch (descMap.attrInt) {
                case 0x0505:
                case 0x0508:
                    // Voltage and current: some units keep reporting entries set before this driver
                    logTrace("ignored electrical attribute ${descMap.attrId} value ${descMap.value}")
                    break

                case 0x050B:
                    Integer watts = getActivePower(descMap.value)
                    if (watts == null) break
                    map.name = 'power'
                    map.value = watts
                    map.unit = 'W'
                    map.descriptionText = "${device.displayName} is delivering ${map.value}${map.unit}"
                    break

                case 0x050D:
                    Integer maxWatts = getActivePower(descMap.value)
                    if (maxWatts == null) break
                    map.name = 'maxPower'
                    map.value = maxWatts
                    map.unit = 'W'
                    map.descriptionText = "The max heating power of ${device.displayName} is ${map.value}${map.unit}"
                    break

                default:
                    logRx("unhandled electrical measurement attribute report - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
                    break
            }
            break

        case 0x0B05: // Diagnostics cluster
            break

        case 0xFF01: // Sinope custom cluster
            switch (descMap.attrInt) {
                case 0x0003: // firmware number (uint16)
                    String fwNumber = Integer.parseInt(descMap.value, 16).toString()
                    logTrace("Firmware number: ${fwNumber}")
                    device.updateDataValue('firmwareNumber', fwNumber)
                    break

                case 0x0004: // firmware version (CharacterString)
                    String fwVersion = decodeZigbeeCharString(descMap.value)
                    logTrace("Firmware version: ${fwVersion} (raw=${descMap.value})")
                    if (fwVersion != null && !fwVersion.isEmpty()) {
                        device.updateDataValue('firmwareVersion', fwVersion)
                    }
                    break

                case 0x0010: // outdoor temperature update
                    logTrace("Outdoor temperature updated to ${descMap.value}")
                    // no event needed
                    break

                case 0x0012: // secondary temperature display update
                    String secondTempMode = constSecondTempDisplayModes[Integer.parseInt(descMap.value, 16)]
                    logTrace("Secondary temp display mode is ${secondTempMode}")
                    if (secondTempMode != null) {
                        device.updateSetting('prefSecondTempDisplay', [value: secondTempMode, type: 'enum'])
                    }
                    // no event needed
                    break

                case 0x0020: // clock time update
                    logTrace("Clock time is ${descMap.value}")
                    break

                case 0x0119: // connected load (uint16, W)
                    map.name = 'connectedLoad'
                    map.value = Integer.parseInt(descMap.value, 16)
                    map.unit = 'W'
                    map.descriptionText = "${device.displayName} connected load is ${map.value}${map.unit}"
                    break

                default:
                    logRx("unhandled custom attribute report - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
                    break
            }
            break

        default:
            logRx("Unhandled attribute report - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
            break
    }

    if (map) {
        // descriptionText already includes the device label — bypass logInfo() to avoid doubling
        if (map.descriptionText && txtEnable != false) log.info(map.descriptionText)
        sendEvent(map)
    }
}

// Custom commands

void setClockTime() {
    Date thermostatDate = new Date()
    long thermostatTimeSec = thermostatDate.getTime().intdiv(1000)
    int thermostatTimezoneOffsetSec = thermostatDate.getTimezoneOffset() * 60
    int currentTimeToDisplay = Math.round(thermostatTimeSec - thermostatTimezoneOffsetSec - 946684800) //time from 2000-01-01 00:00

    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x0020, 0x23, currentTimeToDisplay, [mfgCode: '0x119C'])
    sendZigbeeCommands(cmds)
}

void setDynamicRatingMode(String drState) {
    List<String> cmds = []

    switch (drState) {
        case 'on':
            cmds += zigbee.writeAttribute(0xFF01, 0x0071, 0x28, (int) 0, [mfgCode: '0x119C'])
            cmds += zigbee.writeAttribute(0xFF01, 0x0072, 0x20, (int) Integer.parseInt((prefDynamicRatingPI ?: '255') as String), [mfgCode: '0x119C'])
            break
        case 'off':
            cmds += zigbee.writeAttribute(0xFF01, 0x0071, 0x28, (int) -128, [mfgCode: '0x119C'])
            cmds += zigbee.writeAttribute(0xFF01, 0x0072, 0x20, (int) 255, [mfgCode: '0x119C'])
            cmds += zigbee.writeAttribute(0xFF01, 0x0073, 0x20, (int) 255, [mfgCode: '0x119C'])
            break
        default:
            logError("Invalid DR state ${drState}")
            return
    }

    sendZigbeeCommands(cmds)
}

void setKeypadLockoutMode(String lockoutMode) {
    List<String> cmds = []

    switch (lockoutMode) {
        case 'lock':
            cmds += zigbee.writeAttribute(0x0204, 0x0001, 0x30, 0x01)
            break

        case 'unlock':
            cmds += zigbee.writeAttribute(0x0204, 0x0001, 0x30, 0x00)
            break

        default:
            logError("Invalid keypad lockout request ${lockoutMode}")
            return
    }
    cmds += zigbee.readAttribute(0x0204, 0x0001)  // not every model reports the change

    sendZigbeeCommands(cmds)
}

void setOutdoorTemperature(BigDecimal outdoorTemperature) {
    if (outdoorTemperature == null) {
        return
    }

    double outdoorTemp = outdoorTemperature.toDouble()
    String tempScale = getTemperatureScale()
    logCmd("Received outdoor weather report : ${outdoorTemp} ${tempScale}")

    sendEvent(name: 'outdoorTemperature', value: outdoorTemp, unit: tempScale, descriptionText: "${device.displayName} outdoor temperature set to ${outdoorTemp}${tempScale}")

    // the value sent to the thermostat must be in C
    if (tempScale == 'F') {
        outdoorTemp = fahrenheitToCelsius(outdoorTemp).toDouble()
    }

    int outdoorTempDevice = (int)(outdoorTemp * 100)  // device expects hundredths
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0xFF01, 0x0010, 0x29, outdoorTempDevice, [mfgCode: '0x119C'])
    sendZigbeeCommands(cmds)
}

// Saves the mode as the preference too, so the next configure() keeps it
void setBacklightMode(String mode) {
    if (mode == 'Bedroom' && !isG2Model()) {
        logInfo('this model has no Bedroom backlight mode, using On demand')
        mode = 'On demand'
    }
    if (writeBacklightMode(mode)) device.updateSetting('prefBacklightMode', [value: mode, type: 'enum'])
}

void applyBacklightMode() {
    writeBacklightMode(prefBacklightMode ?: 'Always on')
}

// False, with a warning, for a mode this model does not have
private boolean writeBacklightMode(String mode) {
    Map<String, Integer> modes = isG2Model() ? constBacklightModesG2 : constBacklightModes
    Integer backlightModeAttr = modes[mode]
    if (backlightModeAttr == null) {
        logWarn("no backlight mode ${mode}: use ${modes.keySet().join(', ')}")
        return false
    }

    logDebug("setting display backlight to ${mode} (${backlightModeAttr})")

    List<String> cmds = []
    cmds += zigbee.writeAttribute(0x0201, 0x0402, 0x30, backlightModeAttr, [mfgCode: '0x119C'])
    sendZigbeeCommands(cmds)
    return true
}


// Private methods

private void refreshClockTime() {
    setClockTime()
    runIn(3*3600, 'refreshClockTime')
}

private void refreshMaxPower() {
    List<String> cmds = []
    cmds += zigbee.readAttribute(0x0B04, 0x050D)  // highest power delivered
    sendZigbeeCommands(cmds)
    runIn(12*3600, 'refreshMaxPower')
}

private void setSecondTempDisplay(String mode = (prefSecondTempDisplay ?: 'auto')) {
    Integer secondDisplaySetting = constSecondTempDisplayModes[mode] as Integer

    if (secondDisplaySetting != null) {
        logDebug("setting secondary temperature display to ${mode} (${secondDisplaySetting})")

        List<String> cmds = []
        cmds += zigbee.writeAttribute(0xFF01, 0x0012, 0x30, secondDisplaySetting, [mfgCode: '0x119C'])
        sendZigbeeCommands(cmds)
    } else {
        logWarn("invalid secondary temperature display mode ${mode}")
    }
}

private String backlightHelp() {
    if (!isG2Model()) return 'Always on: full brightness, day and night. On demand: off until a button is pressed.'
    return 'Always on: bright with the lights on, dim in the dark. Bedroom: the same, but off in the dark until a button is pressed. On demand: dim; with the lights on, a button press brightens it.'
}

// Up to 0.0.6 the modes were named off, on and adaptive. A saved mode keeps the value it wrote.
// Bedroom saved on an older unit can only come from a G2 it replaced.
private void renameSavedBacklightMode() {
    // adaptive and Bedroom depend on the generation: wait for a configure() that knows the model
    if (prefBacklightMode in ['adaptive', 'Bedroom'] && !device.getDataValue('model')) return
    String mode = ['off': 'On demand', 'on': 'Always on', 'adaptive': isG2Model() ? 'Bedroom' : 'Always on',
                   'Bedroom': isG2Model() ? null : 'On demand'][prefBacklightMode as String]
    if (mode != null) device.updateSetting('prefBacklightMode', [value: mode, type: 'enum'])
}

private boolean isG2Model() {
    return device?.getDataValue('model')?.contains('-G2') ?: false
}

private int setpointLimitCelsius100(BigDecimal degrees) {
    Integer celsius = (getTemperatureScale() == 'F') ? fahrenheitToCelsius(degrees).toInteger() : degrees.toInteger()
    return Math.min(Math.max(5, celsius), 30) * 100
}

@CompileStatic
private static boolean isSensorError(String value) {
    int raw = hexToSignedInt16(value)
    return raw == 0x7FFD || raw == 0x7FFF || raw == -32768
}

private Double getTemperature(String value) {
    if (value == null) {
        return null
    }
    // Cluster 0x0201 LocalTemperature: signed int16, hundredths of °C
    double celsius = hexToSignedInt16(value) / 100.0d
    if (getTemperatureScale() == 'C') {
        return celsius
    } else {
        return roundToTwoDecimalPlaces(celsiusToFahrenheit(celsius) as Double)
    }
}

@CompileStatic
private static String decodeZigbeeCharString(String raw) {
    if (raw == null || raw.isEmpty()) return null
    if (!raw.matches('[0-9A-Fa-f]+')) return raw
    if (raw.length() < 2) return null
    int length = Integer.parseInt(raw.substring(0, 2), 16)
    if (raw.length() < 2 + length * 2) return null
    StringBuilder sb = new StringBuilder(length)
    for (int i = 0; i < length; i++) {
        int code = Integer.parseInt(raw.substring(2 + i * 2, 4 + i * 2), 16)
        sb.append((char) code)
    }
    return sb.toString()
}

@CompileStatic
private static int hexToSignedInt16(String hex) {
    int v = Integer.parseInt(hex, 16)
    return v > 0x7FFF ? v - 0x10000 : v
}

// Electrical values are raw * multiplier / divisor, both read from the device; null until the divisor is known.
private Double scaleElectrical(String value, String prefix) {
    if (value == null || state."${prefix}Divisor" == null) {
        return null
    }
    int multiplier = (state."${prefix}Multiplier" ?: 1) as int
    return Integer.parseInt(value, 16) * multiplier / ((state."${prefix}Divisor") as Double)
}

private Integer getActivePower(String value) {
    Double watts = scaleElectrical(value, 'acPower')
    return (watts == null) ? null : Math.round(watts) as Integer
}

@CompileStatic
private Double getEnergy(String value) {
    if (value == null) {
        return null
    }
    BigInteger energyWh = new BigInteger(value, 16)
    BigDecimal kWh = new BigDecimal(energyWh).divide(new BigDecimal(1000), 3, RoundingMode.HALF_UP)
    return kWh.doubleValue()
}

@CompileStatic
private Integer getHeatingDemand(String value) {
    if (value == null) {
        return null
    }
    return Integer.parseInt(value, 16)
}

private void sendZigbeeCommands(List cmds) {
    hubitat.device.HubMultiAction hubAction = new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE)
    sendHubCommand(hubAction)
}

@CompileStatic
private Double roundToTwoDecimalPlaces(Double val) {
    return Math.round(val * 100) / 100.0d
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
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logDebug(String m) { if (debugEnable) log.debug "${device.displayName}: ${m}" }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }
void logOta  (String m) { if (txtEnable != false) log.info  logp('📦') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${device.displayName}: ${m}" }
