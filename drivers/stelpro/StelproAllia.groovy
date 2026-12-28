/**
 *  Copyright 2022 Maxime Boissonneault
 *  Copyright 2020 Philippe Charette
 *  Copyright 2018 Stelpro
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
 *  Stelpro Allia/Stello Hilo HT402 Thermostat driver for Hubitat Elevation
 *
 *  https://www.stelpro.com/wp-content/uploads/produits/documents/INS/INS_SAT402ZB_EN.pdf
 *
 *  Notice: some of the code in this driver was initially derived from code found here:
 *             https://github.com/mboisson/Hubitat-Stelpro-Allia-Thermostat
 *             Author: Maxime Boissonneault
 *          which is itself a derivative of:
 *             https://github.com/Philippe-Charette/Hubitat-Stelpro-Maestro-Thermostat
 *             Author: Philippe Charette
 *          which itself was derived from:
 *             https://github.com/stelpro/maestro-thermostat
 *             Author: Stelpro
 *
 */

import java.math.RoundingMode
import groovy.transform.CompileStatic
import groovy.transform.Field
import groovy.json.JsonOutput

@Field static final String CODE_VERSION = "0.0.16"

metadata {
    // singleThreaded: off() clears state.thermostatIsOn while setpoint, temperature and demand reports run parse(), and
    // every driver method saves the whole state when it ends, so a parse() that overlaps off() can restore the flag;
    // heat() then skips its setpoint write and the thermostat stays at 5 C under "heat". All handlers are short.
    definition (name: "Stelpro Allia Zigbee Thermostat",
                namespace: "iamtrep",
                author: "pj",
                description: "Zigbee thermostat for Allia / Stello Hilo HT402",
                singleThreaded: true,
                importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/drivers/stelpro/StelproAllia.groovy"
    ) {
        capability 'Actuator'
        capability 'Configuration'
        capability 'EnergyMeter'
        capability 'Initialize'
        capability 'Refresh'
        capability 'PowerMeter'
        capability 'TemperatureMeasurement'
        capability 'Thermostat'

        attribute "temperatureScale", "string"
        attribute "temperatureAlarm", "enum", ["cleared", "freeze", "heat", "sensor"]
        attribute "keypadLockout", "string"
        attribute "outdoorTemperature", "number"
        attribute "heatingDemand", "number"

        command 'setKeypadLockoutMode', [ [name: "lockoutMode*",
                                           type: "ENUM",
                                           description: "Lock/unlock the thermostat's keypad",
                                           constraints:["lock","unlock"]] ]
        command "setOutdoorTemperature", [[name:"Temperature", type:"NUMBER", description: "Set the outdoor temperature display to this value"]]

        command "increaseHeatSetpoint"
        command "decreaseHeatSetpoint"


        fingerprint profileId: "0104", endpointId: "19", inClusters: "0000,0003,0004,0201,0204", outClusters: "0003,000A,0402", manufacturer: 'Stello', model: 'HT402', deviceJoinName: '(Stelpro/Hilo) Stello HT402 Thermostat'
    }

    preferences {
        input name: "tempChange", type: "number", title: "Temperature change", description: "Minimum temperature reading change to trigger report in Celsius/100, 10..200", range: "10..200", defaultValue: 100
        input name: "powerReport", type: "number", title: "Power change", description: "Minimum wattage difference to trigger power report (1..*)",  range: "1..*", defaultValue: 30
        input name: "reportingSeconds", type: "enum", title: "Status reporting", description: "Maximum time between status reports, even when no change", options:[0: "never", 60: "1 minute", 600:"10 minutes", 3600:"1 hour", 21600:"6 hours", 43200:"12 hours", 86400:"24 hours"], defaultValue: 21600, multiple: false, required: true

        input name: 'infoEnable', type: 'bool', title: 'Enable info logging', defaultValue: true
        input name: 'debugEnable', type: 'bool', title: 'Enable debug level logging', defaultValue: false, submitOnChange: true
        if (debugEnable) {
            input name: 'traceEnable', type: 'bool', title: 'Enable trace level logging', description: "For driver development", defaultValue: false
        }
    }
}

@Field static final Map<String,Integer> constZigbeeManufacturerCodes = [ "Stelpro": 0x1185, "Stello": 0x1297 ]

@Field static final Map constThermostatModes = [ "00":"off", "04":"heat", "05":"eco" ]
@Field static final Map constFanModes = [ "00":"off" ]
@Field static final Map constTempDisplayModes = [ "00":"C", "01":"F" ]
@Field static final Map constKeypadLockoutMap = [ "00":"unlocked", "01":"locked" ]

@Field static final Map constSetpointRange = [ "C": [min: 5, max: 30, step: 0.5], "F": [min: 41, max: 86, step: 1.0] ]

@Field static final Map constTemperatureAlarm = [ cleared: "cleared", freeze: "freeze", heat: "heat", sensor: "sensor" ]
@Field static final int constFreezeThresholdCelsius = 0
@Field static final int constHeatThresholdCelsius = 50

@Field static final Integer constHeatOffSetpoint = 5

// The setpoint heat() restores, in Celsius. A device data value, since a driver switch clears state.
@Field static final String DATA_LAST_SETPOINT = "lastHeatingSetpoint"


// Install/Configure/Refresh

void installed() {
    logCfg('installed()')
    configure()
}

void initialize() {
    logCfg('initialize()')
    if (state.driverVersion != CODE_VERSION) {
        logVer "New/different driver installed since last configure()"
    }
    refresh()
}

void updated() {
    logCfg('updated()')
    configure()
}

void uninstalled() {
    logCfg('uninstalled()')
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    configure()
}

void configure(){
    logCfg "configure..."
    state.driverVersion = CODE_VERSION
    state.remove('reconfigArmedAt')
    // Left behind by the getNeighbors/getRoutes commands removed in June 2026.
    state.remove('neighborTable')
    state.remove('routeTable')
    // Settings of the refresh schedule removed in 0.0.15; unschedule() below drops its job.
    device.removeSetting('refreshScheduleHeating')
    device.removeSetting('refreshScheduleIdle')

    unschedule()
    if (debugEnable || traceEnable) runIn(1800, "logsOff")

    // Configure Default values if null
    if (tempChange == null)
        tempChange = 100 as int
    if (powerReport == null)
        powerReport = 30 as int
    if (reportingSeconds == null)
        reportingSeconds = "21600"
    // Earlier versions kept the remembered setpoint in state.
    Object oldSetpoint = state.remove('lastHeatingSetpoint')
    if (oldSetpoint != null && device.getDataValue(DATA_LAST_SETPOINT) == null) rememberSetpointCelsius(oldSetpoint as BigDecimal)
    if (state.thermostatIsOn == null) {
        // A driver switch clears state, but the mode attribute stays. No off() of ours is pending, so any setpoint
        // reported above 5 C means the thermostat is heating.
        state.thermostatIsOn = device.currentValue("thermostatMode") != "off"
        if (!state.thermostatIsOn) state.offConfirmed = true
    }
    if (device.currentValue("thermostatMode") == null) {
        sendEvent(name: "thermostatMode", value: state.thermostatIsOn ? "heat" : "off")
    }

    // Set unused default values (for Google Home Integration)
    sendEvent(name: "coolingSetpoint", value:getTemperature("0BB8")) // 0x0BB8 =  30 Celsius
    sendEvent(name: "thermostatFanMode", value:"auto")
    sendEvent(name: "temperatureAlarm", value: constTemperatureAlarm.cleared, displayed: false)
	sendEvent(name: "supportedThermostatFanModes", value: JsonOutput.toJson(["auto"]))
	sendEvent(name: "supportedThermostatModes", value: JsonOutput.toJson(["heat", "off"]))
    //setThermostatMode("heat")

    List<String> cmds = []

    //bindings
    cmds += "zdo bind 0x${device.deviceNetworkId} 1 0x019 0x201 {${device.zigbeeId}} {}" // TODO: why is this needed?
    cmds += "delay 200"

    //reporting
    cmds += zigbee.configureReporting(0x201, 0x0000, 0x29, 0, reportingSeconds as int, tempChange as int)   //Attribute ID 0x0000 = local temperature, Data Type: S16BIT
    cmds += zigbee.configureReporting(0x201, 0x0008, 0x20, 0, reportingSeconds as int, 5)   //Attribute ID 0x0008 = pi heating demand, Data Type: U8BIT
    cmds += zigbee.configureReporting(0x201, 0x0012, 0x29, 0, reportingSeconds as int, 1)     //Attribute ID 0x0012 = occupied heat setpoint, Data Type: S16BIT
    cmds += zigbee.configureReporting(0x201, 0x4008, 0x23, 0, reportingSeconds as int, powerReport as int)     //Attribute ID 0x4008 = power usage, Data Type: UINT32 (device encodes as 0x23, not S16 as Z2M's UINT16 would suggest)
    cmds += zigbee.configureReporting(0x201, 0x4009, 0x23, 0, reportingSeconds as int, 10)     //Attribute ID 0x4009 = energy usage, Data Type: UINT32

    cmds += zigbee.configureReporting(0x204, 0x0000, 0x30, 0, reportingSeconds as int)         //Attribute ID 0x0000 = temperature display mode, Data Type: 8 bits enum
    cmds += zigbee.configureReporting(0x204, 0x0001, 0x30, 0, reportingSeconds as int)         //Attribute ID 0x0001 = keypad lockout, Data Type: 8 bits enum

    logTrace "cmds:${cmds}"
    sendZigbeeCommands(cmds)

    refresh()
}

void refresh() {
    logCmd("refresh")
    List<String> cmds = []

    cmds += zigbee.readAttribute(0x201, 0x0000) // Local Temperature
    cmds += zigbee.readAttribute(0x201, 0x0008) // PI Heating State
    cmds += zigbee.readAttribute(0x201, 0x0012) // Heat Setpoint


    // missing a few vendor-specific attributes (see https://www.zigbee2mqtt.io/devices/HT402.html)
    cmds += zigbee.readAttribute(0x201, 0x4001) // Outdoor temperature
    cmds += zigbee.readAttribute(0x201, 0x4008) // power
    cmds += zigbee.readAttribute(0x201, 0x4009) // energy

    cmds += zigbee.readAttribute(0x204, 0x0000) // Temperature Display Mode
    cmds += zigbee.readAttribute(0x204, 0x0001) // Keypad Lockout

    logTrace "refresh cmds:${cmds}"
    sendZigbeeCommands(cmds)
}

// Capabilities

void auto() {
    logWarn('auto(): mode is not available for this device. => Defaulting to heat mode instead.')
}

void cool() {
    logWarn('cool(): mode is not available for this device. => Defaulting to heat mode instead.')
}

void emergencyHeat() {
    logWarn('emergencyHeat(): mode is not available for this device. => Defaulting to heat mode instead.')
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

void setCoolingSetpoint(Number degrees) {
    logWarn("setCoolingSetpoint(${degrees}): is not available for this device")
}

void setThermostatFanMode(String fanmode) {
    logWarn "setThermostatFanMode is not available for this device"
}

void heat() {
    setThermostatMode("heat")
}

void eco() {
    logWarn("eco mode is not available for this device")
}

void off() {
    setThermostatMode("off")
}


void setThermostatMode(String thermostatMode) {
    // This thermostat model does not honor cluster 0x0201 attribute 0x001C (or vendor-specific 0x401C) for setting the system mode,
    // therefore the off state is faked by setting the thermostat's setpoint to constHeatOffSetpoint (5 degrees C)
    // The driver's setpoint attributes remain unchanged while the thermostat is "off", so when turned back to "heat" mode,
    // the thermostat device will be set back to its last known heating setpoint, mimicking the typical thermostat behaviour.

    switch (thermostatMode) {
        case "heat":
            if (state.thermostatIsOn == false) {
                state.thermostatIsOn = true

                // The remembered setpoint is always degrees Celsius. The write goes straight to the device in Celsius,
                // so the hub-scale range check in setHeatingSetpoint() cannot reject it.
                BigDecimal room = device.currentValue("temperature") as BigDecimal
                BigDecimal roomCelsius = (room == null) ? null : celsiusFromScale(room, getTemperatureScale())
                Map celsiusRange = constSetpointRange["C"]
                BigDecimal setpoint = restoreSetpointCelsius(rememberedSetpoint(), roomCelsius, celsiusRange.min as BigDecimal, celsiusRange.max as BigDecimal)
                if (setpoint == null) {
                    logWarn("heat(): no remembered setpoint and no room temperature, thermostat left off")
                    state.thermostatIsOn = false
                    break
                }
                logDebug("heat() setpoint will be ${setpoint} C")
                writeSetpointCelsius(setpoint)
            }
            sendEvent(name:"thermostatMode", value:thermostatMode, descriptionText: "Thermostat mode set to ${thermostatMode}")
            break

        case "off":
            // This model does not appear to honor cluster 0x0201 attribute 0x001C for setting the system mode.
            if (state.thermostatIsOn) {
                // Written in Celsius directly: setHeatingSetpoint() reads its argument in the hub's scale and would reject 5 on a Fahrenheit hub.
                // The remembered setpoint is left alone, it is the one heat() restores.
                logDebug("off() setpoint will be ${constHeatOffSetpoint} C")
                writeSetpointCelsius(constHeatOffSetpoint as BigDecimal)

                state.thermostatIsOn = false
                state.remove('offConfirmed')
                sendEvent(name:"thermostatMode", value:thermostatMode, descriptionText: "Thermostat mode set to ${thermostatMode}")
            }
            break

        default:
            logWarn("invalid thermostat mode requested (${thermostatMode})")
            break
    }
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

    logDebug "setHeatingSetpoint(${degrees} ${temperatureScale})"

    Float celsius = temperatureScaleIsCelsius() ? degrees as Float : (fahrenheitToCelsius(degrees) as Float).round(2)

    if (state.thermostatIsOn) {
        // Thermostat is "on".  Update the thermostat device's setpoint.
        List<String> cmds = []
        cmds += zigbee.writeAttribute(0x201, 0x0012, 0x29, Math.round(celsius * 100) as int)
        cmds += zigbee.readAttribute(0x201, 0x0012)
        sendZigbeeCommands(cmds)
    } else {
        // Thermostat is "off".  Remember requested setpoint, will be used when heat mode is turned back on.
        rememberSetpointCelsius(celsius as BigDecimal)
    }
}

private void writeSetpointCelsius(BigDecimal celsius) {
    List<String> cmds = []
    cmds += zigbee.writeAttribute(0x201, 0x0012, 0x29, setpointHundredths(celsius))
    cmds += zigbee.readAttribute(0x201, 0x0012)
    sendZigbeeCommands(cmds)
}

// Custom commands

// The setpoint a step starts from, in the hub's scale. While off the thermostat reports 5 C, so it is the remembered one.
private BigDecimal setpointToStep() {
    BigDecimal setpoint = device.currentValue("heatingSetpoint") as BigDecimal
    if (state.thermostatIsOn == false) {
        String storedText = rememberedSetpoint()
        BigDecimal stored = storedText == null ? null : new BigDecimal(storedText)
        setpoint = stored == null ? null : (temperatureScaleIsCelsius() ? stored : (celsiusToFahrenheit(stored) as BigDecimal).setScale(1, BigDecimal.ROUND_HALF_UP))
    }
    if (setpoint == null) logWarn "no setpoint to step from yet"
    return setpoint
}

void increaseHeatSetpoint() {
    BigDecimal currentSetpoint = setpointToStep()
    if (currentSetpoint == null) return
    Map range = constSetpointRange[getTemperatureScale()]

    if (currentSetpoint < range.max) {
        setHeatingSetpoint(currentSetpoint + range.step)
    }
}

void decreaseHeatSetpoint() {
    BigDecimal currentSetpoint = setpointToStep()
    if (currentSetpoint == null) return
    Map range = constSetpointRange[getTemperatureScale()]

    if (currentSetpoint > range.min) {
        setHeatingSetpoint(currentSetpoint - range.step)
    }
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

    cmds += zigbee.readAttribute(0x0204, 0x0001)
    sendZigbeeCommands(cmds)
}


void setOutdoorTemperature(BigDecimal preciseDegrees) {
    if (preciseDegrees != null) {
        BigDecimal degrees = preciseDegrees.setScale(1, BigDecimal.ROUND_HALF_UP)

        logDebug "setOutdoorTemperature(${degrees} ${location.temperatureScale})"

        Float celsius = temperatureScaleIsCelsius() ? degrees as Float : (fahrenheitToCelsius(degrees) as Float).round(2)
        int celsiusHundredths = Math.round(celsius * 100)

        List<String> cmds = []
        cmds += zigbee.writeAttribute(0x201, 0x4001, 0x29, celsiusHundredths)
        cmds += zigbee.readAttribute(0x201, 0x4001)
        sendZigbeeCommands(cmds)
    }
}

// Zigbee message parsing

void parse(String description) {
    // configure() records the version, so a lost reconfigure is armed again by a later frame, at most once a minute.
    if (state.driverVersion != CODE_VERSION && now() - ((state.reconfigArmedAt ?: 0L) as long) >= 60000L) {
        state.reconfigArmedAt = now()
        runInMillis(1500, "autoConfigure", [misfire: "ignore"])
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
    } else {
        logWarn("Unhandled unknown command ($description): cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}")
    }
}

private void parseAttributeReport(Map descMap) {
    Map map = [:]

    // inClusters: "0000,0003,0004,0201,0204"

    switch (descMap.cluster) {
        case "0000": // Basic cluster
        case "0003": // Identify cluster
        case "0004": // Groups cluster
            break

        case "0201":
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
                            map.unit = location.temperatureScale
                            map.descriptionText = "Temperature is ${map.value}${map.unit}"
                            updateTemperatureAlarm(map.value, map.unit)
                            break
                    }
                    break

                case "0008":
                    Integer demand = getHeatingDemand(descMap.value)
                    sendEvent(name: "heatingDemand", value: demand, unit: "%", descriptionText: "${device.displayName} is heating at ${demand}% of its capacity")
                    map.name = "thermostatOperatingState"
                    map.value = operatingStateForDemand(demand)
                    map.descriptionText = "Operating state is ${map.value}, at ${demand}% heating demand"
                    break

                case "0012":
                    map.name = "heatingSetpoint"
                    map.value = getTemperature(descMap.value)
                    if (descMap.value == "8000") {        //0x8000  TODO - why?
                        map.value = getTemperature("01F4")  // 5 Celsius (minimum setpoint)
                    }
                    map.unit = location.temperatureScale
                    map.descriptionText = "Heating setpoint is ${map.value}${map.unit}"

                    // also send separate thermostatSetpoint event
                    sendEvent(name:"thermostatSetpoint", value:map.value, unit:map.unit, descriptionText: "Thermostat setpoint is ${map.value}${map.unit}")

                    // remember last heating setpoint
                    // (stored in Celsius; the 5 C "off" value and the 0x8000 sentinel are not user setpoints)
                    BigDecimal reportedCelsius = reportedSetpointCelsius(descMap.value)
                    if (reportedCelsius != null) {
                        rememberSetpointCelsius(reportedCelsius)
                    }
                    if (state.thermostatIsOn == false) followKeypadWhileOff(descMap.value, reportedCelsius)
                    break

                case "001C": // system mode - not used on this model
                    break

                case "4001":
                    map.name = "outdoorTemperature"
                    map.value = getTemperature(descMap.value)
                    map.unit = location.temperatureScale
                    map.descriptionText = "Outdoor temperature is ${map.value}${map.unit}"
                    break

                case "4002":
                case "4004":
                case "4006":
                    logRx "Unknown vendor-specific attribute report 0x4004: ${descMap}"
                    break

                case "4008":
                    map.name = "power"
                    map.value = getPower(descMap.value)
                    map.unit = 'W'
                    map.descriptionText = "Power is ${map.value}${map.unit}"
                    break

                case "4009":
                    map.name = "energy"
                    map.value = getEnergy(descMap.value)
                    map.unit = "kWh"
                    map.descriptionText = "Energy delivered is ${map.value}${map.unit}"
                    break

                case "401C": // vendor-specific system mode - not used on this unit
                    break

                default:
                    logTrace("Unhandled thermostat cluster attribute report - attribute ${descMap.attrId} value ${descMap.value}")
                    break
            }
            break

        case "0204":
            switch (descMap.attrId) {
                case "0000":
                    map.name = "temperatureScale"
                    map.value = constTempDisplayModes[descMap.value]
                    map.descriptionText = "Temperature display mode is ${map.value}"
                    break

                case "0001":
                    map.name = "keypadLockout"
                    map.value = constKeypadLockoutMap[descMap.value]
                    map.descriptionText = "Keypad lockout state is ${map.value}"
                    break

                default:
                    logTrace("Unhandled thermostat control attribute report - attribute ${descMap.attrId} value ${descMap.value}")
                    break
            }
            break

        default:
            logTrace("Unhandled attribute report - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
            break
    }

    if (map) {
        if (map.descriptionText) logInfo(map.descriptionText)
        sendEvent(map)
    } else {
        logRx("Unhandled attribute report - cluster ${descMap.cluster} attribute ${descMap.attrId} value ${descMap.value}")
        logTrace("descMap: ${descMap}")
    }
}

// private methods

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
 * The thermostat has no off mode: a setpoint raised at its keypad while "off" really starts the heat, so the mode
 * goes back to heat. Only once the thermostat has reported the 5 C of off(): a report of the previous setpoint can
 * still arrive after the command.
 * @param reportedCelsius the reported setpoint, null for the "off" value and the 0x8000 sentinel
 */
private void followKeypadWhileOff(String hex, BigDecimal reportedCelsius) {
    if (reportedCelsius == null) {
        if (!hex.equalsIgnoreCase("8000")) state.offConfirmed = true
        return
    }
    if (!state.offConfirmed) return
    state.thermostatIsOn = true
    state.remove('offConfirmed')
    String text = "Thermostat mode is heat, setpoint raised at the thermostat"
    logInfo(text)
    sendEvent(name: "thermostatMode", value: "heat", type: "physical", descriptionText: text)
}

// Data value; falls back to the state key of earlier versions until configure() moves it.
private String rememberedSetpoint() {
    return device.getDataValue(DATA_LAST_SETPOINT) ?: state.lastHeatingSetpoint?.toString()
}

private void rememberSetpointCelsius(BigDecimal celsius) {
    String text = celsius.toPlainString()
    if (device.getDataValue(DATA_LAST_SETPOINT) != text) device.updateDataValue(DATA_LAST_SETPOINT, text)
}

private void autoConfigure() {
    logVer "Detected driver version change"
    configure()
}

private String getDescriptionText(String msg) {
    logInfo(msg)
    return "${device.displayName} : ${msg}"
}

private Integer getPower(String value)
{
    if (value != null) {
        logTrace("getPower: value $value")
        return Integer.parseInt(value, 16)
    }
}

// Device reports Wh as UINT32 (can exceed Integer.MAX_VALUE); emitted in kWh at Wh resolution
private BigDecimal getEnergy(String value)
{
    if (value != null) {
        logTrace("getEnergy: value $value")
        return (Long.parseLong(value, 16) as BigDecimal).movePointLeft(3).setScale(3)
    }
}

//@CompileStatic
private boolean temperatureScaleIsCelsius() {
    return location.temperatureScale == "C"
}

private BigDecimal getTemperature(String value) {
    if (value != null) {
        logTrace("getTemperature: value $value")
        // Cluster 0x0201 LocalTemperature: signed int16, hundredths of °C.
        // Caller filters 0x7FFD/0x7FFF/0x8000 alarm sentinels before invoking
        // this; sign-extension here is defence in depth for future call sites.
        BigDecimal celsius = new BigDecimal(hexToSignedInt16(value)) / 100

        if (temperatureScaleIsCelsius()) {
            return celsius.setScale(1, BigDecimal.ROUND_HALF_UP)
        }

        BigDecimal fahrenheit = celsiusToFahrenheit(celsius)
        return fahrenheit.setScale(1, BigDecimal.ROUND_HALF_UP)
    }
}

// PI heating demand (cluster 0x0201 attribute 0x0008) in percent.
@CompileStatic
private static Integer getHeatingDemand(String value) {
    return value == null ? null : Integer.parseInt(value, 16)
}

// Same threshold as the Sinope thermostat drivers.
@CompileStatic
private static String operatingStateForDemand(int demand) {
    return demand < 5 ? "idle" : "heating"
}

// Pure helpers for the remembered setpoint, which is always degrees Celsius.
@CompileStatic
private static int setpointHundredths(BigDecimal celsius) {
    return celsius.multiply(100.0G).setScale(0, BigDecimal.ROUND_HALF_UP).intValue()
}

@CompileStatic
private static BigDecimal celsiusFromScale(BigDecimal degrees, String scale) {
    if (scale == "C") return degrees
    return degrees.subtract(32.0G).multiply(5.0G).divide(9.0G, 2, BigDecimal.ROUND_HALF_UP)
}

// A 0x0012 report as a user setpoint in Celsius, or null for the "off" value (5 C) and the 0x8000 sentinel.
@CompileStatic
private static BigDecimal reportedSetpointCelsius(String hex) {
    if (hex == null || hex.equalsIgnoreCase("8000")) return null
    int hundredths = hexToSignedInt16(hex)
    if (hundredths == 500) return null
    return new BigDecimal(hundredths).divide(100.0G).setScale(2, BigDecimal.ROUND_HALF_UP)
}

// What heat() writes: the remembered Celsius setpoint (half degrees kept) when it is a plausible one, else the room
// temperature to the nearest half degree, clamped to the range; null when neither exists. A value outside the range
// is ignored: drivers before 0.0.13 stored hub-scale values on a Fahrenheit hub.
@CompileStatic
private static BigDecimal restoreSetpointCelsius(Object stored, BigDecimal roomCelsius, BigDecimal min, BigDecimal max) {
    if (stored != null) {
        BigDecimal s = new BigDecimal(stored.toString())
        if (s >= min && s <= max) return s
    }
    if (roomCelsius == null) return null
    BigDecimal half = roomCelsius.multiply(2.0G).setScale(0, BigDecimal.ROUND_HALF_UP).divide(2.0G)
    return half.max(min).min(max)
}

@CompileStatic
private static int hexToSignedInt16(String hex) {
    int v = Integer.parseInt(hex, 16)
    return v > 0x7FFF ? v - 0x10000 : v
}

private void sendZigbeeCommands(List<String> cmds) {
    sendHubCommand(new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE))
}

void logsOff() {
    logWarn "debug and trace logging disabled"
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
}

// ── Logging ───────────────────────────────────────────────────────────
//   ⬇️ Rx  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  📦 Ota  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${device.displayName}: " }

void logRx   (String m) { if (debugEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (infoEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (infoEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }
void logOta  (String m) { if (infoEnable != false) log.info  logp('📦') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (infoEnable != false) log.info  "${device.displayName}: ${m}" }
void logDebug(String m) { if (debugEnable) log.debug "${device.displayName}: ${m}" }


/*

 ================================================================================================
Node Descriptor
------------------------------------------------------------------------------------------------
▸ Logical Type                              = Zigbee Router
▸ Complex Descriptor Available              = No
▸ User Descriptor Available                 = No
▸ Fragmentation Supported (R23)             = No
▸ Frequency Band                            = Reserved
▸ Alternate PAN Coordinator                 = No
▸ Device Type                               = Full Function Device (FFD)
▸ Mains Power Source                        = Yes
▸ Receiver On When Idle                     = Yes (always on)
▸ Security Capability                       = No
▸ Allocate Address                          = Yes
▸ Manufacturer Code                         = 0x1297
▸ Maximum Buffer Size                       = 82 bytes
▸ Maximum Incoming Transfer Size            = 82 bytes
▸ Primary Trust Center                      = No
▸ Backup Trust Center                       = No
▸ Primary Binding Table Cache               = Yes
▸ Backup Binding Table Cache                = No
▸ Primary Discovery Cache                   = Yes
▸ Backup Discovery Cache                    = Yes
▸ Network Manager                           = Yes
▸ Maximum Outgoing Transfer Size            = 82 bytes
▸ Extended Active Endpoint List Available   = No
▸ Extended Simple Descriptor List Available = No
================================================================================================
Power Descriptor
------------------------------------------------------------------------------------------------
▸ Current Power Mode         = Same as "Receiver On When Idle" from "Node Descriptor" section above
▸ Available Power Sources    = [Constant (mains) power]
▸ Current Power Sources      = [Constant (mains) power]
▸ Current Power Source Level = 100%
================================================================================================
Endpoint 0x19
================================================================================================
Out Cluster: 0x0003 (Identify Cluster)
------------------------------------------------------------------------------------------------
▸ 0x00 | Identify | req
================================================================================================
Out Cluster: 0x000A (Time Cluster)
------------------------------------------------------------------------------------------------
▸ No generated commands
================================================================================================
Out Cluster: 0x0402 (Temperature Measurement Cluster)
------------------------------------------------------------------------------------------------
▸ No generated commands
================================================================================================
In Cluster: 0x0000 (Basic Cluster)
------------------------------------------------------------------------------------------------
▸ 0x0000 | ZCL Version          | req | r-- | uint8  | 03 = 3          | --
▸ 0x0001 | Application Version  | opt | r-- | uint8  | 21 = 33         | --
▸ 0x0002 | Stack Version        | opt | r-- | uint8  | 22 = 34         | --
▸ 0x0003 | HW Version           | opt | r-- | uint8  | 01 = 1          | --
▸ 0x0004 | Manufacturer Name    | opt | r-- | string | Stello          | --
▸ 0x0005 | Model Identifier     | opt | r-- | string | HT402           | --
▸ 0x0006 | Date Code            | req | r-- | string | 20000000 00000 | --
▸ 0x0007 | Power Source         | opt | r-- | enum8  | 00 = Unknown    | --
▸ 0x0010 | Location Description | opt | rw- | string | Thermostat      | --
▸ 0x0011 | Physical Environment | opt | rw- | enum8  | 00              | --
▸ 0xFFFD | Cluster Revision     | req | r-- | uint16 | 0001 = 1        | --
------------------------------------------------------------------------------------------------
▸ No received commands
================================================================================================
In Cluster: 0x0003 (Identify Cluster)
------------------------------------------------------------------------------------------------
▸ 0x0000 | Identify Time    | req | rw- | uint16 | 0000 = 0 seconds | --
▸ 0xFFFD | Cluster Revision | req | r-- | uint16 | 0001 = 1         | --
------------------------------------------------------------------------------------------------
▸ 0x00 | Identify       | req
▸ 0x01 | Identify Query | req
================================================================================================
In Cluster: 0x0004 (Groups Cluster)
------------------------------------------------------------------------------------------------
▸ 0x0000 | Name Support     | req | r-- | map8   | 00 = 00000000 | --
▸ 0xFFFD | Cluster Revision | req | r-- | uint16 | 0001 = 1      | --
------------------------------------------------------------------------------------------------
▸ 0x00 | Add Group                | req
▸ 0x01 | View Group               | req
▸ 0x02 | Get Group Membership     | req
▸ 0x03 | Remove Group             | req
▸ 0x04 | Remove All Groups        | req
▸ 0x05 | Add Group If Identifying | req
================================================================================================
In Cluster: 0x0201 (Thermostat Cluster)
------------------------------------------------------------------------------------------------
▸ 0x0000 | Local Temperature              | req | r-p | int16 | 0866 = 21.5°C | 0..21600
▸ 0x0001 | Outdoor Temperature            | opt | r-- | int16 | 8000 = 0°C    | --
▸ 0x0002 | Occupancy                      | opt | r-- | map8  | 00 = 00000000 | --
▸ 0x0003 | Abs Min Heat Setpoint Limit    | opt | r-- | int16 | 01F4 = 5°C    | --
▸ 0x0004 | Abs Max Heat Setpoint Limit    | opt | r-- | int16 | 0BB8 = 30°C   | --
▸ 0x0005 | Abs Min Cool Setpoint Limit    | opt | r-- | int16 | 02BC = 7°C    | --
▸ 0x0006 | Abs Max Cool Setpoint Limit    | opt | r-- | int16 | 1194 = 45°C   | --
▸ 0x0008 | PI Heating Demand              | opt | r-p | uint8 | 00 = 0        | 0..21600
▸ 0x0009 | HVAC System Type Configuration | opt | rw- | map8  | 00 = 00000000 | --
▸ 0x0010 | Local Temperature Calibration  | opt | rw- | int8  | 00 = Infinity | --
▸ 0x0011 | Occupied Cooling Setpoint      | req | rw- | int16 | 1194 = 45°C   | --
▸ 0x0012 | Occupied Heating Setpoint      | req | rws | int16 | 07D0 = 20°C   | --
▸ 0x0013 | Unoccupied Cooling Setpoint    | opt | rw- | int16 | 1194 = 45°C   | --
▸ 0x0014 | Unoccupied Heating Setpoint    | opt | rw- | int16 | 06A4 = 17°C   | --
▸ 0x0015 | Min Heat Setpoint Limit        | opt | rw- | int16 | 01F4 = 5°C    | --
▸ 0x0016 | Max Heat Setpoint Limit        | opt | rw- | int16 | 0BB8 = 30°C   | --
▸ 0x0017 | Min Cool Setpoint Limit        | opt | rw- | int16 | 02BC = 7°C    | --
▸ 0x0018 | Max Cool Setpoint Limit        | opt | rw- | int16 | 1194 = 45°C   | --
▸ 0x0019 | Min Setpoint Dead Band         | opt | rw- | int8  | 19 = 25       | --
------------------------------------------------------------------------------------------------
▸ 0x00 | Setpoint Raise/Lower | req
================================================================================================
In Cluster: 0x0204 (Thermostat User Interface Configuration Cluster)
------------------------------------------------------------------------------------------------
▸ 0x0000 | Temperature Display Mode | req | r-- | enum8  | 00       | --
▸ 0x0001 | Keypad Lockout           | req | rw- | enum8  | 00       | --
▸ 0xFFFD | Cluster Revision         | req | r-- | uint16 | 0001 = 1 | --
------------------------------------------------------------------------------------------------
▸ No received commands
================================================================================================
Endpoint 0xF2
================================================================================================
Out Cluster: 0x0021 (Green Power Cluster)
------------------------------------------------------------------------------------------------
▸ No generated commands
================================================================================================

 */
