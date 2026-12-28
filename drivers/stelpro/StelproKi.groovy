/*
 *  Stelpro Ki ZigBee Thermostat Driver for Hubitat Elevation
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
 *
 *  Forked from : https://github.com/Philippe-Charette/Hubitat-Stelpro-Ki-ZigBee-Thermostat/
 *
 *  Notice from the original author:
 *
 *     This file is a modified version of the SmartThings Device Hander, found in this repository:
 *              https://github.com/stelpro/Ki-ZigBee-Thermostat
 *
 *     Copyright 2019 Philippe Charette
 *     Copyright 2017 Stelpro
 *
 *     Author: Philippe Charette
 *     Author: Stelpro
 *
 *  Notice from the current author:
 *
 *      Updates/refactoring by PJ
 *
 */

import groovy.transform.CompileStatic
import groovy.transform.Field

@Field static final String CODE_VERSION = "0.1.12"

metadata {
    definition (
        name: "Stelpro Ki and Orleans Zigbee Thermostat",
        namespace: "iamtrep",
        author: "pj",
        description: "Zigbee thermostat for Stelpro Ki (STZB402+) and Orléans convectors (ST218)",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/drivers/stelpro/StelproKi.groovy"
    ) {
        capability "Configuration"
        capability "Refresh"
        capability "TemperatureMeasurement"
        capability "Thermostat"

        attribute "temperatureAlarm", "enum", ["cleared", "freeze", "heat", "sensor"]
        attribute "temperatureDisplayMode", "enum", ["celsius", "fahrenheit"]
        attribute "heatingDemand", "number"
        attribute "keypadLockout", "string"

        command "eco"
        command "increaseHeatSetpoint"
        command "decreaseHeatSetpoint"

        fingerprint profileId: "0104", endpointId: "19", inClusters: "0000,0003,0004,0201,0204", outClusters: "0402",
            manufacturer: "Stelpro", model: "STZB402+", deviceJoinName: "Stelpro Ki ZigBee Thermostat"
        fingerprint profileId: "0104", endpointId: "19", inClusters: "0000,0003,0004,0201,0204", outClusters: "0402",
            manufacturer: "Stelpro", model: "ST218", deviceJoinName: "Stelpro ORLÉANS Convector"
        fingerprint profileId: "0104", endpointId: "19", inClusters: "0000,0003,0201,0204,0004", outClusters: "0402",
            manufacturer: "Stelpro", model: "ST218", deviceJoinName: "Stelpro ORLÉANS Convector"
    }

    preferences {
        input name: "prefKeypadLockout", type: "enum", title: "Do you want to lock your thermostat's physical keypad?",
            options: ["No", "Yes"], defaultValue: "No", required: true
        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: false, required: true, submitOnChange: true
        if (logEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging info (for development purposes)", defaultValue: false
        }
    }
}


// Constants

@Field static final List<String> constSupportedFanModes = ["\"auto\""]
@Field static final List<String> constSupportedThermostatModes = ["\"eco\"", "\"emergency heat\"", "\"heat\"", "\"off\""]

@Field static final Map constModeMap = [ "00": "off", "04": "heat", "05": "eco" ]
@Field static final Map constKeypadLockoutModes = [ "Yes": 0x01, "No": 0x00 ]
@Field static final Map constTemperatureDisplayModes = [ "00": "celsius", "01": "fahrenheit" ]  // ZCL 0x0204/0x0000

@Field static final Map constSetpointRange = [ "C": [min: 5, max: 30, step: 0.5], "F": [min: 41, max: 86, step: 1.0] ]

@Field static final Map constTemperatureAlarm = [ cleared: "cleared", freeze: "freeze", heat: "heat", sensor: "sensor" ]
@Field static final int constFreezeThresholdCelsius = 0
@Field static final int constHeatThresholdCelsius = 50

@Field static final int constReadbackDelay = 500


// Device installation

void installed() {
    runInMillis(500, 'configure')
}

void uninstalled() {
}

void updated() {
    // called when preferences are saved.
    unschedule()
    Integer lockmode = constKeypadLockoutModes[prefKeypadLockout]
    if (lockmode != null) {
        logDebug("setting keypad lock mode to $lockmode (current value is ${device.currentValue("keypadLockout")})")
        List<String> cmds = []
        cmds+= zigbee.writeAttribute(0x204, 0x01, 0x30, lockmode, [:], constReadbackDelay)   // Write Lock Mode
        cmds+= zigbee.readAttribute(0x204, 0x01)
        sendZigbeeCommands(cmds)
    } else {
        logWarn "invalid lock mode ${prefKeypadLockout}"
    }

    // configure() rebuilds reporting and arms logsOff.
    configure()
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    configure()
}

// Capabilities

void configure() {
    logTrace("configure()")

    state.clear()
    state.codeVersion = CODE_VERSION
    // Left behind by the getNeighbors/getRoutes commands removed in June 2026.
    state.remove("neighborTable")
    state.remove("routeTable")

    if (logEnable || traceEnable) runIn(1800, "logsOff")

    // Set supported modes
    sendEvent(name: "supportedThermostatFanModes", value: constSupportedFanModes)
    sendEvent(name: "supportedThermostatModes", value: constSupportedThermostatModes)
    sendEvent(name: "temperatureAlarm", value: constTemperatureAlarm.cleared, displayed: false)

    // Set unused default values (for Google Home Integration)
    sendEvent(name: "coolingSetpoint", value:getTemperature("0BB8")) // 0x0BB8 =  30 Celsius
    sendEvent(name: "thermostatFanMode", value:"auto")
    updateDataValue("lastRunningMode", "heat") // heat is the only compatible mode for this device

     //reporting: cluster, attribute, DataType, minReportInterval (s), maxReportInterval (s), minChange (int)
    List<String> cmds = []

    // From original ST driver. Binding to Thermostat cluster with endpoints reversed.   Not clear why this is needed,
    // but the bind response is successful so let's leave it in.
    cmds += "zdo bind 0x${device.deviceNetworkId} 0x01 0x19 0x201 {${device.zigbeeId}} {}"
    cmds += "delay 200"

    // Thermostat cluster
    cmds += zigbee.configureReporting(0x201, 0x0000, DataType.INT16, 10, 600, 50)                  // local temperature
    cmds += zigbee.configureReporting(0x201, 0x0008, DataType.UINT8, 10, 900, 5)                   // PI heating demand
    cmds += zigbee.configureReporting(0x201, 0x0012, DataType.INT16, 1, 0, 50)                     // occupied heat setpoint
    cmds += zigbee.configureReporting(0x201, 0x001C, DataType.ENUM8, 1, 0)                      // system mode
    cmds += zigbee.configureReporting(0x201, 0x401C, DataType.ENUM8, 1, 0, null, [mfgCode: "0x1185"]) // manufacturer specific setpoint mode

    // Thermostat UI Config cluster
    cmds += zigbee.configureReporting(0x204, 0x0000, DataType.ENUM8, 1, 0)                         // temperature display mode
    cmds += zigbee.configureReporting(0x204, 0x0001, DataType.ENUM8, 1, 0)                         // keypad lockout

    logTrace("${cmds}")
    sendZigbeeCommands(cmds) // Submit zigbee commands

    refresh()
}

void refresh() {
    logDebug "refresh()"

    List<String> cmds = []

    cmds += zigbee.readAttribute(0x201, 0x0000)                      // Local Temperature
    cmds += zigbee.readAttribute(0x201, 0x0008)                      // PI Heating State
    cmds += zigbee.readAttribute(0x201, 0x0012)                      // Heat Setpoint
    cmds += zigbee.readAttribute(0x201, 0x001C)                      // System Mode
    cmds += zigbee.readAttribute(0x201, 0x401C, [mfgCode: "0x1185"]) // Manufacturer-specific System Mode

    cmds += zigbee.readAttribute(0x204, 0x0000)                      // Temperature Display Mode
    cmds += zigbee.readAttribute(0x204, 0x0001)                      // Keypad Lockout

    sendZigbeeCommands(cmds) // Submit zigbee commands
}

void off() {
    logDebug("thermostat commanded off (current value is ${device.currentValue("thermostatMode")})")
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0x201, 0x001C, 0x30, 0, [:], constReadbackDelay)
    cmds += zigbee.readAttribute(0x201, 0x001C)
    sendZigbeeCommands(cmds)
}

void heat() {
    logDebug("thermostat commanded to heat (current value is ${device.currentValue("thermostatMode")})")
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0x201, 0x001C, 0x30, 04, [:], 1000) // MODE
    cmds += zigbee.writeAttribute(0x201, 0x401C, 0x30, 04, [mfgCode: "0x1185"], constReadbackDelay) // SETPOINT MODE
    cmds += zigbee.readAttribute(0x201, 0x001C, [:], constReadbackDelay)
    cmds += zigbee.readAttribute(0x201, 0x401C, [mfgCode: "0x1185"])
    sendZigbeeCommands(cmds)
}

void eco() {
    logDebug("thermostat commanded to eco (current value is ${device.currentValue("thermostatMode")})")
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0x201, 0x001C, 0x30, 04, [:], 1000) // MODE
    cmds += zigbee.writeAttribute(0x201, 0x401C, 0x30, 05, [mfgCode: "0x1185"], constReadbackDelay) // SETPOINT MODE
    cmds += zigbee.readAttribute(0x201, 0x001C, [:], constReadbackDelay)
    cmds += zigbee.readAttribute(0x201, 0x401C, [mfgCode: "0x1185"])
    sendZigbeeCommands(cmds)
}

void cool() {
    logWarn "cool mode is not available for this device. => Defaulting to off mode instead."
    off()
}

void auto() {
    logWarn "auto mode is not available for this device. => Defaulting to heat mode instead."
    heat()
}

void emergencyHeat() {
    // Hubitat's Thermostat capability doesn't include "eco" mode, so we map
    // eco to "emergency heat" for compatibility with dashboards and integrations.
    // Both modes set the thermostat to Stelpro's eco/setback temperature.
    eco()
}

void fanAuto() {
    logWarn "fanAuto mode is not available for this device"
}

void fanCirculate(){
    logWarn "fanCirculate mode is not available for this device"
}

void fanOn(){
    logWarn "fanOn mode is not available for this device"
}

void setThermostatFanMode(String fanmode){
    logWarn "setThermostatFanMode is not available for this device"
}

void setHeatingSetpoint(Integer preciseDegrees) {
    setHeatingSetpoint(new BigDecimal(preciseDegrees))
}

void setHeatingSetpoint(BigDecimal preciseDegrees) {
    if (preciseDegrees == null) {
        logError("setHeatingSetpoint() called with null value")
        return
    }

    String temperatureScale = getTemperatureScale()
    Map range = constSetpointRange[temperatureScale]
    BigDecimal degrees = preciseDegrees.setScale(1, BigDecimal.ROUND_HALF_UP)

    if (degrees < range.min || degrees > range.max) {
        logWarn "setHeatingSetpoint(${degrees}${temperatureScale}) out of range (${range.min}-${range.max}${temperatureScale})"
        return
    }

    logDebug "setHeatingSetpoint(${degrees} ${temperatureScale}) - current value is ${device.currentValue("heatingSetpoint")}"

    Float celsius = (temperatureScale == "C") ? degrees as Float : (fahrenheitToCelsius(degrees) as Float).round(2)
    int celsius100 = Math.round(celsius * 100)

    List<String> cmds = []
    cmds += zigbee.writeAttribute(0x201, 0x0012, 0x29, celsius100, [:], constReadbackDelay) // Write Heat Setpoint
    cmds += zigbee.readAttribute(0x201, 0x0012)
    sendZigbeeCommands(cmds)
}

void setCoolingSetpoint(Number degrees) {
    logWarn "setCoolingSetpoint is not available for this device"
}

void increaseHeatSetpoint() {
    BigDecimal currentSetpoint = device.currentValue("heatingSetpoint")
    Map range = constSetpointRange[getTemperatureScale()]

    if (currentSetpoint < range.max) {
        setHeatingSetpoint(currentSetpoint + range.step)
    }
}

void decreaseHeatSetpoint() {
    BigDecimal currentSetpoint = device.currentValue("heatingSetpoint")
    Map range = constSetpointRange[getTemperatureScale()]

    if (currentSetpoint > range.min) {
        setHeatingSetpoint(currentSetpoint - range.step)
    }
}

void setThermostatMode(String value) {
    switch (value) {
        case "heat":
        case "auto":
            heat()
            break

        case "emergency heat":
        case "eco":
            eco()
            break

        case "cool":
        case "off":
        default:
            off()
            break
    }
}

// Event parsing

void parse(String description) {
    // configure() records the version (and its state.clear() drops the lastRx/lastTx keys of 0.1.7 and earlier), so a
    // lost reconfigure is armed again by a later frame, at most once a minute.
    if (state.codeVersion != CODE_VERSION && now() - ((state.reconfigArmedAt ?: 0L) as long) >= 60000L) {
        state.reconfigArmedAt = now()
        runInMillis(1500, "autoConfigure", [misfire: "ignore"])
    }

    Map descMap = zigbee.parseDescriptionAsMap(description)
    logTrace("parse() - description = ${descMap}")

    if (descMap.attrId != null) {
        // device attribute report
        Object lastDemand = device.currentValue("heatingDemand")
        Map reported = [:]
        parseAttributeReport(descMap, reported)
        descMap.additionalAttrs?.each { add ->
            add.cluster = descMap.cluster
            parseAttributeReport(add, reported)
        }
        if (reported) updateOperatingState(reported, lastDemand)
    } else if (descMap.profileId == "0000") {
        // ZigBee Device Object (ZDO) command
        logTrace("Unhandled ZDO command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    } else if (descMap.profileId == "0104" && descMap.clusterId != null) {
        // ZigBee Home Automation (ZHA) global command
        if (descMap.command == "04" || descMap.command == "07") {
            parseResponse(descMap)
        } else {
            logTrace("Unhandled ZHA global command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
        }
    } else if (description?.startsWith('enroll request')) {
        logRx "Received enroll request"
    } else if (description?.startsWith('zone status')  || description?.startsWith('zone report')) {
        logRx "Zone status: $description"
    } else {
        logWarn("Unhandled unknown command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    }
}

// @param reported filled with the values the operating state depends on
private void parseAttributeReport(Map descMap, Map reported) {
    Map map = [:]

    // Main switch over all available cluster IDs
    //
    // fingerprint : inClusters: "0000, 0003, 0004, 0201, 0204"
    //
    switch (descMap.cluster) {
        case "0000": // Basic cluster
        case "0003": // Identify cluster
        case "0004": // Groups cluster
			break

        case "0201":
            // Thermostat cluster
            switch (descMap.attrId) {
                case "0000": // temperature
                    int intVal = Integer.parseInt(descMap.value, 16)
                    switch (intVal) {
                        case 0x7FFD: // freeze alarm
                            map.name = "temperatureAlarm"
                            map.value = constTemperatureAlarm.freeze
                            map.descriptionText = "Freeze alarm triggered by sensor"
                            break
                        case 0x7FFF: // overheat alarm
                            map.name = "temperatureAlarm"
                            map.value = constTemperatureAlarm.heat
                            map.descriptionText = "Overheat alarm triggered by sensor"
                            break
                        case 0x8000: // sensor unavailable
                            map.name = "temperatureAlarm"
                            map.value = constTemperatureAlarm.sensor
                            map.descriptionText = "Temperature sensor unavailable"
                            break
                        default:
                            map.name = "temperature"
                            map.value = getTemperature(descMap.value)
                            map.unit = getTemperatureScale()
                            map.descriptionText = "Temperature is ${map.value}${map.unit}"

                            // also update temperature alarm state
                            updateTemperatureAlarm(map.value, map.unit)

                            reported.temperature = map.value
                            break
                    }
                    break

                case "0008": // PI heat demand
                    Integer demand = getHeatingDemand(descMap.value)
                    reported.heatingDemand = demand
                    sendEvent(name: "heatingDemand", value: demand, unit: "%", descriptionText: "${device.displayName} is heating at ${demand}% of its capacity")
                    return

                case "0012": // heating setpoint
                    map.name = "heatingSetpoint"
                    if (descMap.value == "8000") {
                        map.value = getTemperature("01F4")  // 5 Celsius (minimum setpoint)
                    }
                    else {
                        map.value = getTemperature(descMap.value)
                    }
                    map.unit = getTemperatureScale()
                    map.descriptionText = "Heating setpoint is ${map.value}${map.unit}"

                    // also send separate thermostatSetpoint event
                    sendEvent(name:"thermostatSetpoint", value:map.value, unit:map.unit, descriptionText:"Thermostat setpoint is ${map.value}${map.unit}")

                    reported.heatingSetpoint = map.value
                    break

                case "001C": // system mode
                    if (descMap.value == "00") {
                        // Off is unambiguous — emit immediately. Store it so a 401C that
                        // follows (refresh, or a reported setpoint mode) can't flip it to heat.
                        state.storedSystemMode = "off"
                        map.name = "thermostatMode"
                        map.value = "off"
                        map.descriptionText = "Thermostat mode is set to ${map.value}"
                        reported.thermostatMode = map.value
                    } else {
                        // System mode "04" (heat) could be heat or eco — need setpoint mode to decide.
                        // Store and request the manufacturer-specific setpoint mode attribute.
                        state.storedSystemMode = constModeMap[descMap.value]
                        logRx "System mode is ${descMap.value} (${state.storedSystemMode}), requesting setpoint mode"
                        sendZigbeeCommands(zigbee.readAttribute(0x201, 0x401C, [mfgCode: "0x1185"]))
                        return
                    }
                    break

                case "401C": // manufacturer-specific setpoint mode
                    if (state.storedSystemMode == "heat" || state.storedSystemMode == null) {
                        // Setpoint mode determines the real mode (heat vs eco)
                        map.name = "thermostatMode"
                        map.value = constModeMap[descMap.value]
                        map.descriptionText = "Thermostat mode is set to ${map.value}"
                        logRx "Setpoint mode ${descMap.value} resolved final mode to ${map.value}"
                        reported.thermostatMode = map.value
                    } else {
                        // System was off — ignore the setpoint mode
                        logRx "Ignoring setpoint mode ${descMap.value} because system mode is ${state.storedSystemMode}"
                        return
                    }
                    break

                default:
                    logTrace "Unhandled attribute ${descMap.attrId} with value ${descMap.value}"
                    break
            }
            break

        case "0204": // Thermostat UI config cluster
            switch (descMap.attrId) {
                case "0000":  // TemperatureDisplayMode
                    String displayMode = constTemperatureDisplayModes[descMap.value]
                    if (displayMode == null) {
                        logTrace "Unknown temperature display mode ${descMap.value}"
                        return
                    }
                    map.name = "temperatureDisplayMode"
                    map.value = displayMode
                    map.descriptionText = "Temperature display mode is set to ${map.value}"
                    break

                case "0001":  // KeypadLockout
                    map.name = "keypadLockout"
                    map.value = descMap.value == "00" ? "unlocked" : "locked"
                    map.descriptionText = "Thermostat keypad lockout set to ${map.value}"
                    String lockPref = descMap.value == "00" ? "No" : "Yes"
                    if ((prefKeypadLockout ?: "No") != lockPref) {
                        device.updateSetting("prefKeypadLockout", [value: lockPref, type: "enum"])
                    }
                    break

                default:
                    logTrace "Unhandled thermostat UI config attribute ${descMap.attrId} with value ${descMap.value}"
                    break
            }
            break

        default:
            logTrace "Unhandled attribute report : cluster=${descMap.cluster} attrId=${descMap.attrId} value=${descMap.value}"
            break
    }

    if (map) {
        // The thermostat re-reports its setpoint often: info logs the changes only.
        boolean repeat = map.name == 'heatingSetpoint' && map.value == device.currentValue(map.name)
        sendEvent(map)
        if (map.descriptionText) {
            if (repeat) logDebug("${map.descriptionText}")
            else logInfo("${map.descriptionText}")
        }
        logRx("event sent: ${map}")
    } else {
        logTrace("Unhandled attribute report - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
    }
}

void parseResponse(Map descMap) {
    switch (descMap.clusterInt) {
        case 0x0201:
        	logRx("Received response for Thermostat cluster (${descMap.data}) ${descMap}")
            break

        case 0x0204:
        	logRx("Received response for Thermostat UI cluster (${descMap.data}) ${descMap}")
            break

        default:
            logTrace("Unhandled response: ${descMap}")
            break
    }
}

// Callback helpers

void logsOff() {
    logWarn "debug and trace logging disabled"
    device.updateSetting("logEnable",[value:"false",type:"bool"])
    device.updateSetting("traceEnable",[value:"false",type:"bool"])
}

// Private methods

/**
 * Evaluate temperature against alarm thresholds and update the temperatureAlarm attribute if needed.
 */
private void updateTemperatureAlarm(BigDecimal temperature, String unit) {
    BigDecimal celsiusValue = (unit == "C") ? temperature : fahrenheitToCelsius(temperature)
    String currentAlarm = device.currentValue("temperatureAlarm")

    if (celsiusValue <= constFreezeThresholdCelsius) {
        if (currentAlarm != constTemperatureAlarm.freeze) {
            sendEvent(name: "temperatureAlarm", value: constTemperatureAlarm.freeze, descriptionText: "Freeze alarm at ${temperature}${unit}")
        }
    } else if (celsiusValue >= constHeatThresholdCelsius) {
        if (currentAlarm != constTemperatureAlarm.heat) {            
            sendEvent(name: "temperatureAlarm", value: constTemperatureAlarm.heat, descriptionText: "Overheat alarm at ${temperature}${unit}")
        }
    } else if (currentAlarm != null && currentAlarm != constTemperatureAlarm.cleared) {
        sendEvent(name: "temperatureAlarm", value: constTemperatureAlarm.cleared, descriptionText: "Temperature alarm cleared at ${temperature}${unit}")
    }
}

/**
 * Work out thermostatOperatingState from the demand, setpoint, room temperature and mode.
 * @param reported everything the current message brought: an event is not readable right after it is sent
 * @param lastDemand the demand before that message
 */
private void updateOperatingState(Map reported, Object lastDemand) {
    Closure<Object> latest = { String name -> reported.containsKey(name) ? reported[name] : device.currentValue(name) }
    Object demand = latest("heatingDemand")
    if (demand == null) return
    boolean demandChanged = (demand as Integer) != (lastDemand as Integer)
    String current = device.currentValue("thermostatOperatingState")
    String opState = latest("thermostatMode") == "off" ? "idle" :
        operatingStateFor(demand as Integer, demandChanged, latest("heatingSetpoint") as BigDecimal, latest("temperature") as BigDecimal, getTemperatureScale(), current)
    String text = "Operating state set to ${opState}"
    if (opState == current) logDebug(text)
    else logInfo(text)
    sendEvent(name: "thermostatOperatingState", value: opState, descriptionText: text)
}

private void autoConfigure() {
    logVer "Detected driver version change"
    configure()
}

private void sendZigbeeCommands(List<String> cmds) {
    logTrace "Sending Zigbee messages ➡️ device: ${cmds}"
    sendHubCommand(new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE))
}

private BigDecimal getTemperature(String value) {
    try {
        // Cluster 0x0201 LocalTemperature: signed int16, hundredths of °C.
        // Caller filters 0x7FFD/0x7FFF/0x8000 alarm sentinels before invoking
        // this; sign-extension here is defence in depth for future call sites.
        BigDecimal celsius = new BigDecimal(hexToSignedInt16(value)) / 100

        if (getTemperatureScale() == "C") {
            return celsius.setScale(1, BigDecimal.ROUND_HALF_UP)
        }

        BigDecimal fahrenheit = celsiusToFahrenheit(celsius)
        return fahrenheit.setScale(1, BigDecimal.ROUND_HALF_UP)
    } catch (Exception e) {
        logError "getTemperature: Cannot parse '${value}' as hex: ${e}"
        return null
    }
}

// PI heating demand (cluster 0x0201 attribute 0x0008) in percent.
@CompileStatic
private static Integer getHeatingDemand(String value) {
    return value == null ? null : Integer.parseInt(value, 16)
}

// Heating from 5 % demand, as in the Sinope thermostat drivers, with one correction: once the setpoint is below the
// room, the thermostat can go on reporting its last demand for hours instead of 0. Half a degree Celsius or more below
// is therefore idle. Closer than that it may heat at a partial demand (the room comes in steps of half a degree), so
// the state then changes only with the demand: a frozen one stays idle while the room cools down to the setpoint.
@CompileStatic
private static String operatingStateFor(int demand, boolean demandChanged, BigDecimal setpoint, BigDecimal room, String scale, String current) {
    if (demand < 5) return "idle"
    if (setpoint == null || room == null || setpoint >= room) return "heating"
    if (room.subtract(setpoint) >= (scale == "F" ? 0.9G : 0.5G)) return "idle"
    return demandChanged || current == null ? "heating" : current
}

@CompileStatic
private static int hexToSignedInt16(String hex) {
    int v = Integer.parseInt(hex, 16)
    return v > 0x7FFF ? v - 0x10000 : v
}

// ── Logging ───────────────────────────────────────────────────────────
//   ⬇️ Rx  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  📦 Ota  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${device.displayName}: " }

void logRx   (String m) { if (logEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (logEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (logEnable) log.debug logp('⏰') + m }
void logOta  (String m) { if (txtEnable != false) log.info  logp('📦') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${device.displayName}: ${m}" }
void logDebug(String m) { if (logEnable) log.debug "${device.displayName}: ${m}" }


/*

 The Stelpro Ki thermostat uses two separate ZigBee attributes to represent the mode:                                        
                  
  - 001C (System Mode) — standard ZigBee thermostat cluster attribute. Values: "00" = off, "04" = heat.                                               
  - 401C (Setpoint Mode) — manufacturer-specific attribute (Stelpro 0x1185). Values: "00" = (no specific setpoint mode), "04" = heat, "05" = eco.     
                                                                                                                                                      
  The key insight is that heat and eco both require System Mode 04. The difference between them is only visible in the Setpoint Mode attribute. Look  
  at how modes are commanded (lines 191–206):

  - heat(): writes 001C = 04, then 401C = 04
  - eco(): writes 001C = 04, then 401C = 05

  So when a mode change happens, we get two attribute reports in sequence. The original return null logic was trying to avoid emitting a
  premature/incorrect thermostatMode event:

  Case 001C (System Mode) — value "04":

  When System Mode reports "04" (heat), we don't yet know if the actual mode is "heat" or "eco" — that depends on the Setpoint Mode (401C) report
  that follows. So the code returns early to wait for the 401C report to determine the real mode. Without this, we'd emit thermostatMode =
  "heat" and then immediately overwrite it with "eco" a moment later.

  Case 401C (Setpoint Mode) — value "00":

  When Setpoint Mode reports "00", it means the thermostat is in "off" mode (no active setpoint mode). The 001C report will carry the actual mode
  ("00" = off). So returning early here avoids emitting an event with constModeMap["00"] = "off" from 401C, deferring to the 001C report instead.

  In short: the two attributes arrive as a pair, and each return null was skipping the "less informative" half to avoid emitting a redundant or wrong
  intermediate event.

 */
