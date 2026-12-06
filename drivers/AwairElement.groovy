// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 *  Hubitat Driver for the Awair Element
 *
 *  Using Awair Element's local API feature. See this article for details:
 *    https://support.getawair.com/hc/en-us/articles/360049221014-Awair-Element-Local-API-Feature
 *
 *  License: CC-0 public domain
 *
 *  Originally refactored from this code: https://raw.githubusercontent.com/srvrguy/Hubitat-AwAir/master/AwAir_Driver.groovy
 *
 */

import groovy.transform.CompileStatic
import groovy.transform.Field
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap

metadata {
    definition(name: "Awair Element",
               namespace: "iamtrep",
               author: "pj",
               description: "Local API driver for Awair Element air quality monitors",
               importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/drivers/AwairElement.groovy"
    ) {
        capability "AirQuality"
        capability "CarbonDioxideMeasurement"
        capability "Configuration"
        capability "Initialize"
        capability "Refresh"
        capability "RelativeHumidityMeasurement"
        capability "Sensor"
        capability "TemperatureMeasurement"

        attribute "pm10", "number"
        attribute "pm25", "number"
        attribute "voc", "number"
        attribute "awairScore", "number"

        attribute "aiq_desc", "ENUM", ["unknown", "poor", "fair", "good"]
        attribute "pm10_desc", "ENUM", ["unknown", "hazardous", "bad", "poor", "fair", "good"]
        attribute "pm25_desc", "ENUM", ["unknown", "hazardous", "bad", "poor", "fair", "good"]
        attribute "co2_desc", "ENUM", ["unknown", "hazardous", "bad", "poor", "fair", "good"]
        attribute "voc_desc", "ENUM", ["unknown", "hazardous", "bad", "poor", "fair", "good"]
        attribute "healthStatus", "enum", ["online", "offline"]
    }

    preferences {
        input name: "ip", type: "text", title: "IP Address", description: "IP of Awair Device", required: true, defaultValue: "192.168.1.3"
        input name: "pollingInterval", type: "number", title: "Time (seconds) between status checks", defaultValue: 300

        input name: "tempOffset", type: "decimal", title: "Temperature offset (°${location.temperatureScale}, signed)", defaultValue: 0
        input name: "correctHumidityForTemp", type: "bool", title: "Correct humidity for the temperature offset", defaultValue: false
        input name: "humidityOffset", type: "decimal", title: "Humidity offset (% RH, signed)", defaultValue: 0

        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging info", defaultValue: false, required: true, submitOnChange: true
        if (debugEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging info (for development purposes)", defaultValue: false
        }
    }
}

@Field static final String CODE_VERSION = "0.3.4"
// Failed polls log at warn until this many in a row, then once at error, then at
// warn every OUTAGE_REMINDER_MS until a poll succeeds.
@Field static final int FAILURE_ERROR_THRESHOLD = 3
@Field static final long OUTAGE_REMINDER_MS = 3_600_000L
@Field static final String constLocalPathToAirData = "/air-data/latest"
@Field static final String constLocalPathToConfig = "/settings/config/data"
// Per device: the last air-data timestamp seen, in epoch ms. The device's clock sets it, so it moves
// only when the device takes a new reading. In memory: empty after a code push or reboot, and the
// first poll then sends everything.
@Field static final ConcurrentHashMap<String, Long> LAST_REPORT = new ConcurrentHashMap<>()

// Runs when the driver is installed
void installed() {
    logDebug "installed..."
    resetAttributes()
    state.version = CODE_VERSION
    initialize()
}

// Runs when the driver preferences are saved/updated
void updated() {
    if (pollingInterval != null && (pollingInterval as int) < 10) {
        logWarn "pollingInterval too low, using 10 seconds"
        device.updateSetting("pollingInterval", [type: "number", value: 10])
    }
    initialize()
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    initialize()
}

// Convergence point: install, preference save, driver change and hub start all land here.
void initialize() {
    initState()
    configure()
    runIn(2, "poll", [misfire: "ignore"])
}

void refresh() {
    poll()
}

void uninstalled() {
    unschedule()
    String prefix = "${device.id}:"
    LAST_REPORT.keySet().findAll { String k -> k.startsWith(prefix) }.each { LAST_REPORT.remove(it) }
}

private void initState() {
    if (state.version != CODE_VERSION) {
        logVer "New driver version detected: ${CODE_VERSION} (previous: ${state.version})"
        unschedule("poll")
        state.version = CODE_VERSION
        // 0.3.2 and earlier kept per-poll AQI intermediates in state; nothing read them.
        ['avgPM25', 'aqiBreakpoint', 'rawAqi'].each { state.remove(it) }
    }
    if (state.pm25readings == null) state.pm25readings = []
}

private void resetAttributes() {
    //Clear and initialize any state variables
    state.clear()
    state.pm25readings = []

    //Set some initial values
    processEvent("voc", -1, "ppb", "voc is ${-1} ppb")
    processEvent("pm10", -1, "ug/m3", "pm10 is ${-1} ug/m3")
    processEvent("pm25", -1, "ug/m3", "pm25 is ${-1} ug/m3")
    processEvent("awairScore", -1, "", "awairScore is ${-1}")
    processEvent("temperature", -1, "°${location.temperatureScale}", "Temperature is ${-1}°${location.temperatureScale}")
    processEvent("carbonDioxide", -1, "ppm", "carbonDioxide is ${-1} ppm")
    processEvent("humidity", -1, "%", "humidity is ${-1}")
    processEvent("airQualityIndex", -1, "", "Current calculated AQI is -1")

    processEvent("aiq_desc", "unknown")
    processEvent("voc_desc", "unknown")
    processEvent("co2_desc", "unknown")
    processEvent("pm10_desc", "unknown")
    processEvent("pm25_desc", "unknown")
}

void configure() {
    try {
        Map<String, String> httpParams = [
                uri        : "http://${ip}",
                path       : constLocalPathToConfig,
                contentType: "application/json"
        ]

        asynchttpGet('parseConfig', httpParams)
    } catch (URISyntaxException e) {
        logError "Invalid URI in configure() (check IP address setting): http://${ip} - ${e.message}"
    } catch (Exception e) {
        logError "configure(): ${e}"
    }
}

// Runs on its own after a code push, so the version check lives here too; the runIn below re-arms the poll.
void poll() {
    initState()
    try {
        Map<String, String> httpParams = [
                uri        : "http://${ip}",
                path       : constLocalPathToAirData,
                contentType: "application/json"
        ]

        asynchttpGet('processAwairData', httpParams)
    } catch (URISyntaxException e) {
        pollFailed("invalid URI (check IP address setting): http://${ip} - ${e.message}")
    } catch (Exception e) {
        pollFailed("poll(): ${e}")
    }

    runIn((pollingInterval ?: 300) as int, "poll", [misfire: "ignore"])
}


// private methods

private void parseConfig(response, data) {
    if (response.hasError()) {
        logError "HTTP error in parseConfig(): ${response.getErrorMessage()}"
        return
    }
    if (response.getStatus() == 200 || response.getStatus() == 207) {
        try {
            Map awairConfig = parseJson(response.data)
            logTrace "parseConfig(): ${awairConfig}"

            //Awair UUID
            updateDataValue("Device UUID", awairConfig.device_uuid)

            //Awair MAC
            updateDataValue("MAC Address", awairConfig.wifi_mac)

            //Awair Firmware Version
            updateDataValue("Firmware", awairConfig.fw_version)
        } catch (groovy.json.JsonException e) {
            logError "Malformed JSON from config endpoint: ${e.message} - raw: ${response.data}"
        } catch (Exception e) {
            logError "Failed to process config response: ${e}"
        }
    } else {
        logError "HTTP response error in parseConfig() - STATUS ${response.getStatus()}"
    }
}


// Temperature offset is entered in the hub display scale; convert the delta to Celsius for the correction math.
// A temperature *difference* of N °F equals N / 1.8 °C.
private double tempOffsetCelsius() {
    double off = (tempOffset ?: 0) as double
    return (location.temperatureScale == "F") ? (off / 1.8d) : off
}

// Magnus-Tetens saturation vapor pressure (hPa) as a function of temperature in °C.
@CompileStatic
private static double satVaporPressure(double tempC) {
    return 6.1094d * Math.exp((17.625d * tempC) / (tempC + 243.04d))
}

// fresh: the device took a new reading, so the value goes out with plain sendEvent, changed or
// not. Otherwise the answer repeats an earlier reading and only a changed value goes out.
// Logs at info only a value that changed.
private void processEvent(String name, def value, String unit = null, String description = null, boolean fresh = true) {
    if (value == null) return
    Map evt = [
        name : name,
        value: value
    ]

    if (unit != null) {
        evt.unit = unit
    }

    if (description != null) {
        evt.descriptionText = description
    }

    boolean changed = device.currentState(name)?.value != value.toString()
    if (fresh) sendEvent(evt)
    else sendChanged(evt)
    if (changed && description != null) logInfo description
    else logDebug "event${changed ? '' : ' (unchanged)'}: ${evt}"
}

// True when the air-data timestamp is newer than the last one seen for this device and address,
// and records it. A missing or unreadable timestamp counts as a repeat.
private boolean isNewReading(String timestamp) {
    Long t = parseTimestamp(timestamp)
    if (t == null) return false
    String key = "${device.id}:${ip}".toString()
    Long last = LAST_REPORT.get(key)
    if (last != null && t <= last) return false
    LAST_REPORT.put(key, t)
    return true
}

// The device writes ISO-8601 UTC, e.g. 2026-11-24T15:38:24.111Z.
private static Long parseTimestamp(String ts) {
    if (!ts) return null
    try {
        return OffsetDateTime.parse(ts).toInstant().toEpochMilli()
    } catch (Exception ignored) {
        return null
    }
}

// Air Quality Thresholds
@Field static final Map<Integer, String> VOC_THRESHOLDS = [8332: "hazardous", 3333: "bad", 1000: "poor", 333: "fair"]
@Field static final Map<Integer, String> PM10_THRESHOLDS = [75: "hazardous", 55: "bad", 35: "poor", 15: "fair"]
@Field static final Map<Integer, String> PM25_THRESHOLDS = [75: "hazardous", 55: "bad", 35: "poor", 15: "fair"]
@Field static final Map<Integer, String> CO2_THRESHOLDS = [2500: "hazardous", 1500: "bad", 1000: "poor", 600: "fair"]
@Field static final Map<Integer, String> AIQ_THRESHOLDS = [80: "good", 60: "fair"]

private void processAwairData(response, data) {
    if (response.hasError()) {
        pollFailed("HTTP error: ${response.getErrorMessage()}")
        return
    }
    if (response.getStatus() == 200 || response.getStatus() == 207) {
        try {
            Map awairData = parseJson(response.data)
            logTrace "processAwairData(): ${awairData}"
            String ts = awairData.timestamp as String
            boolean fresh = isNewReading(ts)
            if (!fresh) logDebug "no new reading since ${ts}"

            // VOC
            processAirQualityMetric("voc", awairData.voc, "ppb", VOC_THRESHOLDS, "good", "voc_desc", fresh)

            // PM 10
            processAirQualityMetric("pm10", awairData.pm10_est, "ug/m3", PM10_THRESHOLDS, "good", "pm10_desc", fresh)

            // PM 2.5
            processAirQualityMetric("pm25", awairData.pm25, "ug/m3", PM25_THRESHOLDS, "good", "pm25_desc", fresh)

            // EPA AQI calculation: a repeated reading does not enter the average. Without a
            // timestamp every answer counts, as before.
            List readings = (state.pm25readings ?: []) as List
            if (awairData.pm25 != null && (fresh || !ts)) {
                readings << awairData.pm25
                state.pm25readings = readings
            }
            int currAqi = calculateAqi()
            processEvent("airQualityIndex", currAqi, "", "Current calculated AQI is ${currAqi}", fresh)

            // AIQ Score - https://support.getawair.com/hc/en-us/articles/19504367520023-Understanding-Awair-Score-and-Air-Quality-Factors-Measured-By-Awair-Element
            processAirQualityMetric("awairScore", awairData.score, "", AIQ_THRESHOLDS, "poor", "aiq_desc", fresh)

            // Temperature — device reports °C; apply the offset in Celsius, convert to display scale at the emit edge
            Double rawTempC = (awairData.temp != null) ? (awairData.temp as double) : null
            double offsetC = tempOffsetCelsius()
            Double correctedTempC = (rawTempC != null) ? (rawTempC + offsetC) : null
            if (correctedTempC != null) {
                String temperature = convertTemperatureIfNeeded(correctedTempC as BigDecimal, "c", 1)
                processEvent("temperature", temperature, "°${location.temperatureScale}", "Temperature is ${temperature}°${location.temperatureScale}", fresh)
            }

            // CO2
            processAirQualityMetric("carbonDioxide", awairData.co2, "ppm", CO2_THRESHOLDS, "good", "co2_desc", fresh)

            // Humidity — optionally correct RH for the temperature offset (hold absolute humidity constant), then apply the flat offset
            if (awairData.humid != null) {
                double rh = awairData.humid as double
                if (correctHumidityForTemp && rawTempC != null && offsetC != 0.0d) {
                    rh = rh * satVaporPressure(rawTempC) / satVaporPressure(correctedTempC)
                }
                rh += (humidityOffset ?: 0) as double
                rh = Math.max(0.0d, Math.min(100.0d, rh))
                int humidity = Math.round(rh) as int
                processEvent("humidity", humidity, "%", "humidity is ${humidity}%", fresh)
            }
            pollSucceeded()
        } catch (groovy.json.JsonException e) {
            pollFailed("malformed JSON from air-data endpoint: ${e.message} - raw: ${response.data}")
        } catch (Exception e) {
            pollFailed("failed to process air data response: ${e}")
        }
    } else {
        pollFailed("HTTP status ${response.getStatus()}")
    }
}

// --- Outage handling ---

// Warn below FAILURE_ERROR_THRESHOLD, one error at it, then a warn every OUTAGE_REMINDER_MS.
private void pollFailed(String msg) {
    long t = now()
    int n = ((state.pollFailures ?: 0) as int) + 1
    state.pollFailures = n
    if (n == 1) state.pollFailingSince = t
    long since = state.pollFailingSince as long
    if (n < FAILURE_ERROR_THRESHOLD) {
        logWarn "poll failed (${n}/${FAILURE_ERROR_THRESHOLD}): ${msg}"
    } else if (n == FAILURE_ERROR_THRESHOLD) {
        logError "Awair unreachable at ${ip} since ${formatClock(since)}: ${msg}"
        state.lastOutageReminder = t
        updateHealth("offline", "Awair unreachable at ${ip}")
    } else if (t - ((state.lastOutageReminder ?: 0L) as long) >= OUTAGE_REMINDER_MS) {
        logWarn "Awair still unreachable after ${formatDuration(t - since)} (${n} polls failed): ${msg}"
        state.lastOutageReminder = t
    } else {
        logDebug "poll failed (${n}): ${msg}"
    }
}

private void pollSucceeded() {
    int n = (state.pollFailures ?: 0) as int
    String recovery = null
    if (n >= FAILURE_ERROR_THRESHOLD) {
        recovery = "Awair back after ${formatDuration(now() - (state.pollFailingSince as long))} (${n} polls failed)"
        logInfo recovery
    } else if (n > 0) {
        logDebug "poll recovered after ${n} failed"
    }
    state.remove("pollFailures")
    state.remove("pollFailingSince")
    state.remove("lastOutageReminder")
    // Sent on change only; the recovery line rides on the online event that ends an outage.
    updateHealth("online", recovery ?: "reporting")
}

private String formatClock(long t) {
    return new Date(t).format("yyyy-MM-dd HH:mm", location.timeZone)
}

private static String formatDuration(long ms) {
    long minutes = ms.intdiv(60000L)
    if (minutes < 60) return "${minutes} min"
    return "${minutes.intdiv(60L)} h ${minutes % 60} min"
}

// The category follows its metric: sent with it, on the same fresh/repeat rule.
private void processAirQualityMetric(String metricName, Number level, String unit,
                                     Map<Integer, String> thresholds, String defaultDesc, String descAttribute,
                                     boolean fresh = true) {
    if (level == null) return
    processEvent(metricName, level, unit, "${metricName} is ${level} ${unit}", fresh)

    String newDesc = thresholds.find { threshold, desc ->
        level > threshold
    }?.value ?: defaultDesc

    processEvent(descAttribute, newDesc, null, "${descAttribute} is ${newDesc}", fresh)
}

// AQI calculations

// AQI PM2.5 Breakpoints
// From data at https://aqs.epa.gov/aqsweb/documents/codetables/aqi_breakpoints.html
// Using "PM2.5 - Local Conditions" data
// Updated 2021 July 19
@Field static final List<Map<String, Object>> AQI_BREAKPOINTS = [
    [bpLow: 0.0d, bpHigh: 12.0d, aqiLow: 0, aqiHigh: 50, category: "Good"],
    [bpLow: 12.1d, bpHigh: 35.4d, aqiLow: 51, aqiHigh: 100, category: "Moderate"],
    [bpLow: 35.5d, bpHigh: 55.4d, aqiLow: 101, aqiHigh: 150, category: "Unhealthy for Sensitive Groups"],
    [bpLow: 55.5d, bpHigh: 150.4d, aqiLow: 151, aqiHigh: 200, category: "Unhealthy"],
    [bpLow: 150.5d, bpHigh: 250.4d, aqiLow: 201, aqiHigh: 300, category: "Very Unhealthy"],
    [bpLow: 250.5d, bpHigh: 350.4d, aqiLow: 301, aqiHigh: 400, category: "Hazardous"],
    [bpLow: 350.5d, bpHigh: 500.4d, aqiLow: 401, aqiHigh: 500, category: "Hazardous"],
    [bpLow: 500.5d, bpHigh: 99999.9d, aqiLow: 501, aqiHigh: 999, category: "Hazardous"]
]

@Field static final int MAX_PM25_READINGS = 5

// Calculate the AQI based on the stored PM2.5 Values
private int calculateAqi() {
    List readings = (state.pm25readings ?: []) as List

    // Maintain rolling window of PM2.5 readings
    while (readings.size() > MAX_PM25_READINGS) {
        readings.removeAt(0)
    }
    state.pm25readings = readings

    if (readings.isEmpty()) return 0

    // Calculate average PM2.5
    double totalPM25 = 0.0d
    for (Double reading : readings) {
        totalPM25 += reading
    }
    double avgPM25 = totalPM25 / readings.size()

    // Find appropriate AQI breakpoint tier
    Map<String, Object> aqiTier = findAqiTier(avgPM25)

    // Apply AQI formula: ((AQI_high - AQI_low) / (BP_high - BP_low)) * (PM2.5 - BP_low) + AQI_low
    double rawAqi = calculateRawAqi(aqiTier, avgPM25)

    return Math.round(rawAqi) as int
}

@CompileStatic
private Map<String, Object> findAqiTier(double avgPM25) {
    for (int i = AQI_BREAKPOINTS.size() - 1; i >= 0; i--) {
        if (avgPM25 >= (AQI_BREAKPOINTS[i]['bpLow'] as double)) {
            return AQI_BREAKPOINTS[i]
        }
    }
    return AQI_BREAKPOINTS.first()
}

@CompileStatic
private double calculateRawAqi(Map<String, Object> aqiTier, double avgPM25) {
    int aqiHigh = aqiTier['aqiHigh'] as int
    int aqiLow = aqiTier['aqiLow'] as int
    double bpHigh = aqiTier['bpHigh'] as double
    double bpLow = aqiTier['bpLow'] as double

    return ((aqiHigh - aqiLow) / (bpHigh - bpLow)) * (avgPM25 - bpLow) + aqiLow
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

// Returns true when the event was sent. Values compare as text, the way the hub stores them.
// An attribute the metadata does not declare has no current value and is sent every time.
boolean sendChanged(Map evt) {
    if (evt.value == null) return false
    if (device.currentState(evt.name as String)?.value == evt.value.toString()) return false
    sendEvent(evt)
    return true
}

// Called by the parent with the service's own evidence: offline while the service is
// unreachable or reports the device offline. The reason goes in the event description.
void updateHealth(String status, String reason = null) {
    String prev = device.currentValue("healthStatus")
    String why = reason ? ": ${reason}" : ""
    if (!sendChanged(name: "healthStatus", value: status, descriptionText: "${device.displayName} is ${status}${why}")) return
    if (prev == null) return
    if (status == "offline") logWarn "offline${why}"
    else logInfo "back online"
}
