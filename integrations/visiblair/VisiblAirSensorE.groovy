// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 * VisiblAir Sensor E — Child Driver (Air Quality: CO2, T, H, VOC, Pressure, PM, Battery, AQI)
 *
 * For models E and E-Lite. Part of the VisiblAir Manager integration.
 * All communication goes through the parent app.
 */

import groovy.transform.CompileStatic
import groovy.transform.Field

@Field static final String CODE_VERSION = "0.2.2"

metadata {
    definition(
        name: "VisiblAir Sensor E",
        namespace: "iamtrep",
        author: "pj",
        description: "CO₂, temperature, humidity, VOC, pressure, PM, AQI",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/integrations/visiblair/VisiblAirSensorE.groovy"
    ) {
        capability "AirQuality"
        capability "Battery"
        capability "CarbonDioxideMeasurement"
        capability "PressureMeasurement"
        capability "Refresh"
        capability "RelativeHumidityMeasurement"
        capability "Sensor"
        capability "TemperatureMeasurement"

        attribute "timestamp", "date"
        attribute "calibration", "date"
        attribute "vocIndex", "number"
        attribute "pm01", "number"
        attribute "pm05", "number"
        attribute "pm10", "number"
        attribute "pm25", "number"
        attribute "pm40", "number"
        attribute "pm50", "number"
        attribute "pm100", "number"

        attribute "lastSeen", "date"
        attribute "healthStatus", "enum", ["online", "offline"]
        attribute "firmwareUpdateAvailable", "enum", ["true", "false"]

        command "reboot"
        command "calibrate"
        command "updateFirmware"
    }
}

@Field static final int DEBUG_LOG_TIMEOUT = 1800
@Field static final int MAX_PM25_READINGS = 5

// AQI PM2.5 breakpoints (EPA)
@Field static final List<Map<String, Object>> AQI_BREAKPOINTS = [
    [bpLow: 0.0d, bpHigh: 12.0d, aqiLow: 0, aqiHigh: 50],
    [bpLow: 12.1d, bpHigh: 35.4d, aqiLow: 51, aqiHigh: 100],
    [bpLow: 35.5d, bpHigh: 55.4d, aqiLow: 101, aqiHigh: 150],
    [bpLow: 55.5d, bpHigh: 150.4d, aqiLow: 151, aqiHigh: 200],
    [bpLow: 150.5d, bpHigh: 250.4d, aqiLow: 201, aqiHigh: 300],
    [bpLow: 250.5d, bpHigh: 350.4d, aqiLow: 301, aqiHigh: 400],
    [bpLow: 350.5d, bpHigh: 500.4d, aqiLow: 401, aqiHigh: 500],
    [bpLow: 500.5d, bpHigh: 99999.9d, aqiLow: 501, aqiHigh: 999]
]

preferences {
    section("Sensor Settings") {
        input name: "sensorDescription", type: "text", title: "Sensor description"
        input name: "co2Offset", type: "number", title: "CO2 offset (ppm)"
        input name: "temperatureOffset", type: "decimal", title: "Temperature offset (\u00B0C)"
        input name: "humidityOffset", type: "number", title: "Humidity offset (%)"
        input name: "calibrationCO2Level", type: "number", title: "CO2 calibration baseline (ppm)"
        input name: "sampleRatePref", type: "number", title: "Sample rate (seconds)", range: "60..3600"
        input name: "audibleAlertLevel", type: "number", title: "Audible alert CO2 level (0 = off)"
        input name: "displayRefresh", type: "number", title: "Display refresh (seconds)"
        input name: "displaySleepTimeout", type: "number", title: "Display sleep timeout (0 = always on)"
        input name: "temperatureUnit", type: "enum", title: "Temperature unit on sensor display", options: ["C", "F"]
    }
    section("Logging") {
        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
        if (debugEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
        }
    }
}

void installed() {
    logDebug "installed"
    state.pm25readings = []
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
}

void updated() {
    if (debugEnable || traceEnable) runIn(DEBUG_LOG_TIMEOUT, turnOffDebugLogging)
    pushConfigChanges()
}

private void pushConfigChanges() {
    String uuid = device.getDataValue("uuid")
    if (!uuid) return

    Map overrides = [:]
    if (sensorDescription != null) overrides.description = sensorDescription
    if (co2Offset != null) overrides.co2Offset = co2Offset
    if (temperatureOffset != null) overrides.temperatureOffset = temperatureOffset
    if (humidityOffset != null) overrides.humidityOffset = humidityOffset
    if (calibrationCO2Level != null) overrides.calibrationCO2Level = calibrationCO2Level
    if (sampleRatePref != null) overrides.sampleRate = sampleRatePref
    if (audibleAlertLevel != null) overrides.audibleAlertLevel = audibleAlertLevel
    if (displayRefresh != null) overrides.displayRefresh = displayRefresh
    if (displaySleepTimeout != null) overrides.displaySleepTimeout = displaySleepTimeout
    if (temperatureUnit != null) overrides.temperatureUnit = temperatureUnit

    if (overrides.size() > 0) {
        logDebug "pushing config changes: ${overrides}"
        parent.updateSensorConfig(uuid, overrides)
    }
}

void refresh() {
    parent.refreshSensor(device.deviceNetworkId)
}

void reboot() {
    String uuid = device.getDataValue("uuid")
    if (uuid) parent.sendFirmwareCommand(uuid, "flagRebootRequested")
}

void calibrate() {
    String uuid = device.getDataValue("uuid")
    if (uuid) parent.sendFirmwareCommand(uuid, "flagCalibrationRequested")
}

void updateFirmware() {
    String uuid = device.getDataValue("uuid")
    if (uuid) parent.sendFirmwareCommand(uuid, "flagFirmwareUpdate")
}

// Parent-fed child: nothing to reconfigure, so a push is only recorded.
private void checkVersion() {
    if (state.version == CODE_VERSION) return
    logVer "New version: ${CODE_VERSION} (was: ${state.version})"
    state.version = CODE_VERSION
}

// Called by the parent after each poll: offline while the API is unreachable or samples are stale.
void setHealthStatus(String status, String reason) {
    String previous = device.currentValue("healthStatus") as String
    sendEvent(name: "healthStatus", value: status, descriptionText: "${device.displayName} is ${status}: ${reason}")
    if (status == previous) return
    if (status == "offline") logWarn "offline: ${reason}"
    else logInfo "online"
}

void updateSensorData(Map data) {
    checkVersion()
    if (!data) return
    logTrace "updateSensorData: ${data}"

    data.each { String key, value ->
        switch (key) {
            case "lastSampleCo2":
                Number co2 = unwrapNumeric(value)
                if (co2 != null) {
                    sendEvent(name: "carbonDioxide", value: co2, unit: "ppm", descriptionText: "CO2 is ${co2} ppm")
                    logInfo "CO2 is ${co2} ppm"
                }
                break
            case "lastSampleTemperature":
                Number rawTemp = unwrapNumeric(value)
                if (rawTemp != null) {
                    String temp = convertTemperatureIfNeeded(rawTemp, "c", 1)
                    String unit = "\u00B0${location.temperatureScale}"
                    sendEvent(name: "temperature", value: temp, unit: unit, descriptionText: "Temperature is ${temp}${unit}")
                    logInfo "Temperature is ${temp}${unit}"
                }
                break
            case "lastSampleHumidity":
                Number humidity = unwrapNumeric(value)
                if (humidity != null) {
                    sendEvent(name: "humidity", value: humidity, unit: "%", descriptionText: "Humidity is ${humidity}%")
                    logInfo "Humidity is ${humidity}%"
                }
                break
            case "lastSamplePressure":
                Number pressure = unwrapNumeric(value)
                if (pressure != null) {
                    sendEvent(name: "pressure", value: pressure, unit: "mBar", descriptionText: "Pressure is ${pressure} mBar")
                    logInfo "Pressure is ${pressure} mBar"
                }
                break
            case "lastSampleBattPct":
                Number battery = unwrapNumeric(value)
                if (battery != null) {
                    sendEvent(name: "battery", value: battery, unit: "%", descriptionText: "Battery is ${battery}%")
                    logInfo "Battery is ${battery}%"
                }
                break
            case "lastSampleVocIndex":
                Number voc = unwrapNumeric(value)
                if (voc != null) {
                    sendEvent(name: "vocIndex", value: voc, descriptionText: "VOC index is ${voc}")
                    logInfo "VOC index is ${voc}"
                }
                break
            case "lastSamplePm01":
                Number pm01 = unwrapNumeric(value)
                if (pm01 != null) sendEvent(name: "pm01", value: pm01, unit: "ug/m3")
                break
            case "lastSamplePm05":
                Number pm05 = unwrapNumeric(value)
                if (pm05 != null) sendEvent(name: "pm05", value: pm05, unit: "ug/m3")
                break
            case "lastSamplePm10":
                Number pm10 = unwrapNumeric(value)
                if (pm10 != null) sendEvent(name: "pm10", value: pm10, unit: "ug/m3")
                break
            case "lastSamplePm25":
                Number pm25 = unwrapNumeric(value)
                if (pm25 != null) {
                    sendEvent(name: "pm25", value: pm25, unit: "ug/m3")
                    updateAqi(pm25)
                }
                break
            case "lastSamplePm40":
                Number pm40 = unwrapNumeric(value)
                if (pm40 != null) sendEvent(name: "pm40", value: pm40, unit: "ug/m3")
                break
            case "lastSamplePm50":
                Number pm50 = unwrapNumeric(value)
                if (pm50 != null) sendEvent(name: "pm50", value: pm50, unit: "ug/m3")
                break
            case "lastSamplePm100":
                Number pm100 = unwrapNumeric(value)
                if (pm100 != null) sendEvent(name: "pm100", value: pm100, unit: "ug/m3")
                break
            // --- Timestamps ---
            case "lastSampleTimeStamp":
                sendEvent(name: "timestamp", value: value)
                break
            case "lastCalibration":
                sendEvent(name: "calibration", value: value)
                break
            case "lastSeenTimeStamp":
                sendEvent(name: "lastSeen", value: value)
                break

            // --- Device info ---
            case "firmwareVersion":
                setMetadata("firmwareVersion", value)
                break
            case "latestFirmwareVersion":
                setMetadata("latestFirmwareVersion", value)
                String current = device.getDataValue("firmwareVersion") ?: ""
                String latest = (value ?: "") as String
                boolean updateAvail = latest != "" && latest != current
                sendEvent(name: "firmwareUpdateAvailable", value: updateAvail ? "true" : "false")
                break
            case "model":
                setMetadata("model", value)
                break
            case "modelVersion":
                setMetadata("modelVersion", value)
                break

            // --- Config sync to preferences ---
            case "sampleRate":
                state.sampleRate = value
                setNumberPref("sampleRatePref", value)
                break
            case "co2Offset":
                setNumberPref("co2Offset", value)
                break
            case "temperatureOffset":
                setDecimalPref("temperatureOffset", value)
                break
            case "humidityOffset":
                setNumberPref("humidityOffset", value)
                break
            case "description":
                device.updateSetting("sensorDescription", [value: value as String, type: "text"])
                break
            case "calibrationCO2Level":
                setNumberPref("calibrationCO2Level", value)
                break
            case "audibleAlertLevel":
                setNumberPref("audibleAlertLevel", value)
                break
            case "displayRefresh":
                setNumberPref("displayRefresh", value)
                break
            case "displaySleepTimeout":
                setNumberPref("displaySleepTimeout", value)
                break
            case "temperatureUnit":
                device.updateSetting("temperatureUnit", [value: value as String, type: "enum"])
                break
            default:
                logTrace "unhandled field: ${key}=${value}"
                break
        }
    }
}

// --- AQI ---

private void updateAqi(Number pm25Value) {
    List<Number> readings = (state.pm25readings ?: []) as List<Number>
    readings << pm25Value
    while (readings.size() > MAX_PM25_READINGS) {
        readings.removeAt(0)
    }
    state.pm25readings = readings

    if (readings.isEmpty()) return

    double totalPM25 = 0.0d
    for (Number reading : readings) {
        totalPM25 += (reading as double)
    }
    double avgPM25 = totalPM25 / readings.size()

    Map<String, Object> tier = findAqiTier(avgPM25)
    int aqi = Math.round(calculateRawAqi(tier, avgPM25)) as int

    sendEvent(name: "airQualityIndex", value: aqi, descriptionText: "AQI is ${aqi}")
    logInfo "AQI is ${aqi}"
}

@CompileStatic
private static Map<String, Object> findAqiTier(double avgPM25) {
    for (int i = AQI_BREAKPOINTS.size() - 1; i >= 0; i--) {
        if (avgPM25 >= (AQI_BREAKPOINTS[i]['bpLow'] as double)) {
            return AQI_BREAKPOINTS[i]
        }
    }
    return AQI_BREAKPOINTS.first()
}

@CompileStatic
private static double calculateRawAqi(Map<String, Object> tier, double avgPM25) {
    int aqiHigh = tier['aqiHigh'] as int
    int aqiLow = tier['aqiLow'] as int
    double bpHigh = tier['bpHigh'] as double
    double bpLow = tier['bpLow'] as double
    return ((aqiHigh - aqiLow) / (bpHigh - bpLow)) * (avgPM25 - bpLow) + aqiLow
}

// --- Helpers ---

// A configuration value from the cloud as a number, or null when it is missing or not numeric.
// A bare cast throws on null, and an exception here would skip the rest of this sensor's update.
static Integer configInt(Object v) {
    BigDecimal d = configDecimal(v)
    return d == null ? null : d.intValue()
}

static BigDecimal configDecimal(Object v) {
    if (v == null) return null
    if (v instanceof Number) return new BigDecimal(v.toString())
    try { return new BigDecimal(v.toString().trim()) } catch (NumberFormatException e) { return null }
}

private void setNumberPref(String name, Object value) {
    Integer n = configInt(value)
    if (n != null) device.updateSetting(name, [value: n, type: "number"])
}

private void setDecimalPref(String name, Object value) {
    BigDecimal d = configDecimal(value)
    if (d != null) device.updateSetting(name, [value: d, type: "decimal"])
}

@CompileStatic
static Number unwrapNumeric(Object value) {
    if (value instanceof Map) {
        Map m = (Map) value
        if (m.containsKey("Float64")) return m.get("Float64") as Number
        if (m.containsKey("Int64")) return m.get("Int64") as Number
    }
    if (value instanceof Number) return (Number) value
    String s = value.toString().trim()
    if (s.isEmpty()) return null
    try {
        return new BigDecimal(s)
    } catch (NumberFormatException ignored) {
        return null
    }
}

void turnOffDebugLogging() {
    logWarn "debug logging disabled"
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
}

// Firmware and model are device metadata: data values survive a driver switch, which clears
// state. Also drops the state key earlier versions wrote.
private void setMetadata(String key, Object value) {
    state.remove(key)
    if (value != null) device.updateDataValue(key, value.toString())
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
