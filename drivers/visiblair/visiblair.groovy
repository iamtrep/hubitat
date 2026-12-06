// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 * Basic driver for VisiblAir sensor (formerly CO2.click) - https://visiblair.com/
 *
 * DEPRECATED: superseded by the VisiblAir integration (integrations/visiblair/, VisiblAir Manager),
 * which discovers every sensor on the account and reports healthStatus. No longer maintained.
 *
 * NOTE: this driver requires instantiating one device per sensor, by inputting user id, device id
 * and access token in the settings page.
 */
metadata {
    definition(
        name: "VisiblAir Sensor",
        namespace: "iamtrep",
        author: "pj",
        description: "Deprecated: use the VisiblAir Manager integration",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/drivers/visiblair/visiblair.groovy"
    ) {
        capability "Battery"
        capability "CarbonDioxideMeasurement"
        capability "Initialize"
        capability "PressureMeasurement"
        capability "Refresh"
        capability "RelativeHumidityMeasurement"
        capability "Sensor"
        capability "TemperatureMeasurement"

        attribute "timestamp", "date" // lastSampleTimeStamp
        attribute "calibration", "date" // lastCalibration
        attribute "healthStatus", "enum", ["online", "offline"]

        command "reboot"
        command "calibrate"
        command "updateFirmware"
        //command "resetWifiSettings"   // after this command, sensor will be unreachable until a WiFi network is joined.

        //command "setBatteryLevel", ["number"] // for debug purposes
        //command "arbitraryGet", ["string"] // for debug purposes
    }
}

import groovy.transform.CompileStatic
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

@Field static final String CODE_VERSION = "0.1.9"
// Decrypted access token, kept in memory only: decrypt() costs ~350 ms on a C-8 Pro, ~830 ms
// on a C-7. Keyed by device id; value [ciphertext, plaintext].
@Field static final ConcurrentHashMap<String, List<String>> TOKEN_CACHE = new ConcurrentHashMap<>()
@Field static final String constCO2ClickURL = 'https://environment-monitor-01.co2.click:11000/api/v1'
@Field static final String constVisiblairURL = 'https://api.visiblair.com:11000/api/v1'
@Field static final int DEBUG_LOG_TIMEOUT = 1800
@Field static final int HTTP_TIMEOUT = 15
// Cloud outage handling: warn per failed poll below the threshold, one error at it,
// then a warn every OUTAGE_REMINDER_MS until a poll succeeds.
@Field static final int FAILURE_ERROR_THRESHOLD = 3
@Field static final long OUTAGE_REMINDER_MS = 3_600_000L

preferences {
    section("API parameters") {
        input "userid", "text", title: "CO2.Click User ID", required: true
        input "token", "password", title: state.tokenEnc ? "Access Token (stored, enter only to change it)" : "Access Token",
              required: !state.tokenEnc
        /* TODO: enumerate sensors and add child devices */
        input "uuid", "text", title: "Sensor UUID", required: true
        input("pollRate", "number", title: "Sensor Polling Rate (minutes)\nZero for no polling:", defaultValue:0, range: "0..*")
    }
    section("Logging") {
        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging info", defaultValue: false, required: true, submitOnChange: true
        if (debugEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging info (for development purposes)", defaultValue: false
        }
    }
}

// Utility functions

void turnOffDebugLogging() {
    logWarn "debug logging disabled..."
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
}

private void updateDeviceAttribute(String aKey, aValue, String aUnit = "", String aDescription = "") {
    sendEvent(name: aKey, value: aValue, unit: aUnit, descriptionText: aDescription)
    if (aDescription != "") logInfo(aDescription)
}

// driver methods

void installed() {
    logDebug "installed..."
    state.version = CODE_VERSION
    updateDeviceAttribute("battery", 100, "%")
    initialize()
}

void uninstalled() {
    unschedule()
    TOKEN_CACHE.remove(device.id.toString())
}

void updated() {
    storeToken()
    initialize()
}

// The token is typed into a preference, then kept only encrypted (0.1.8 and earlier left it
// in the preference). Runs on every save and once after an upgrade.
private void storeToken() {
    if (!settings.token) return
    state.tokenEnc = encrypt(settings.token as String)
    TOKEN_CACHE.remove(device.id.toString())
    device.removeSetting("token")
}

private String tokenValue() {
    if (settings.token) return settings.token as String
    String enc = state.tokenEnc as String
    if (!enc) return null
    String key = device.id.toString()
    List<String> hit = TOKEN_CACHE.get(key)
    if (hit && hit[0] == enc) return hit[1]
    try {
        String plain = decrypt(enc)
        TOKEN_CACHE.put(key, [enc, plain])
        return plain
    } catch (Exception e) {
        logError "The stored access token can't be read (${e.message}), as after a hub restore; enter it again"
        state.remove("tokenEnc")
        TOKEN_CACHE.remove(key)
        return null
    }
}

// Convergence point: install, preference save and hub start all land here.
void initialize() {
    checkVersion()
    logWarn "this driver is deprecated and no longer maintained; use the VisiblAir Manager integration"
    if (debugEnable || traceEnable) runIn(DEBUG_LOG_TIMEOUT, "turnOffDebugLogging")

    if (pollRate == null)
        device.updateSetting("pollRate", [value: 0, type: "number"])

    scheduleNextRefresh()

    refresh()
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
}

void poll() {
    refresh()
}

// Records only: refresh() re-arms its own schedule, so a push leaves nothing to reconfigure.
private void checkVersion() {
    if (state.version == CODE_VERSION) return
    logVer "New driver version detected: ${CODE_VERSION} (previous: ${state.version})"
    state.version = CODE_VERSION
    storeToken()
}

void refresh() {
    checkVersion()
    if (!uuid || !tokenValue()) {
        logWarn "Sensor UUID and Access Token must be configured before polling"
        return
    }

    getDeviceValuesFromAPI("sensor?uuid=${uuid}&viewToken=${tokenValue()}")

    scheduleNextRefresh()
}

private void scheduleNextRefresh() {
    unschedule("refresh")
    if (pollRate > 0) {
        int delay = (pollRate as int) * 60 - 7 + new Random().nextInt(15)
        runIn(delay, "refresh", [misfire: "ignore"])
    }
}

// for debug purposes only
void setBatteryLevel(Number level) {
    logDebug "setBatteryLevel(${level}) was called"
    updateDeviceAttribute("battery", level)
}

// translate JSON keys to device attributes
void refreshSensorData(Map retData) {
    if (!retData) return

    retData.each {
        switch (it.key) {
            case "firmwareVersion":
                setMetadata("firmwareVersion", it.value)
                break
            case "lastSampleTemperature":
                String temp = convertTemperatureIfNeeded(it.value, "c", 1)
                String unit = "°${location.temperatureScale}"
                updateDeviceAttribute("temperature", temp, unit, "Temperature is ${temp}${unit}")
                break
            case "lastSampleHumidity":
                updateDeviceAttribute("humidity", it.value, "%", "Humidity is ${it.value}%")
                break
            case "lastSampleCo2":
                updateDeviceAttribute("carbonDioxide", it.value, "ppm", "CO2 is ${it.value}ppm")
                break
            case "lastSamplePressure":
                Number pressure = (it.value instanceof Map) ? it.value.Float64 : it.value
                updateDeviceAttribute("pressure", pressure, "mBar", "Pressure is ${pressure}mBar")
                break
            case "lastSampleBattPct":
                Number battery = (it.value instanceof Map) ? it.value.Float64 : it.value
                updateDeviceAttribute("battery", battery, "%", "Battery level is ${battery}%")
                break
            case "lastSampleTimeStamp":
                updateDeviceAttribute("timestamp", it.value, "", "Timestamp of last sample is ${it.value}")
                break
            case "lastCalibration":
                updateDeviceAttribute("calibration", it.value, "")
                break
            case "model":
                setMetadata("model", it.value)
                break
            case "modelVersion":
                setMetadata("modelVersion", it.value)
                break
            case "modelVariant":
                setMetadata("modelVariant", it.value)
                break
            case "sampleRate":
                state.sampleRate = it.value // in s
                break
            case "temperatureUnit":
                state.temperatureUnit = it.value
                break
            default:
                logDebug "attribute not handled: ${it.key}=${it.value}"
                break
        }
    }
}


void getDeviceValuesFromAPI(String command) {
    // Split any inline "?a=b&c=d" into a query map. On 2.5.1.x asynchttpGet silently
    // drops an inline URI query string, so the params must go via the query: key.
    String path = command
    Map<String, String> query = [:]
    int q = command.indexOf('?')
    if (q >= 0) {
        path = command.substring(0, q)
        for (String pair : command.substring(q + 1).split('&')) {
            if (!pair) continue
            String[] kv = pair.split('=', 2)
            query[kv[0]] = (kv.length > 1) ? kv[1] : ''
        }
    }

    Map requestParams = [
        uri: "${constVisiblairURL}/${path}",
        headers: [
            requestContentType: 'application/json',
            contentType: 'application/json'
        ],
        timeout: HTTP_TIMEOUT
    ]
    if (query) requestParams.put('query', query)

    asynchttpGet("getDeviceValuesFromAPI_async", requestParams, [cmd: path])
}

void getDeviceValuesFromAPI_async(resp, data) {
    try {
        if (resp.hasError()) {
            // hasError() is true for any non-2xx status, so a 401 lands here.
            if (resp.getStatus() == 401) pollFailed("HTTP 401 Unauthorized for '${data.cmd}' - check access token")
            else pollFailed("HTTP error: ${resp.getErrorMessage()}")
            return
        }

        logNet "${resp.properties} - ${data.cmd} - ${resp.getStatus()}"

        if (resp.getStatus() == 200 || resp.getStatus() == 207) {
            if (resp.data) {
                String cmd = data.cmd
                int end = cmd.indexOf('?')
                if (end >= 0) {
                    cmd = data.cmd.substring(0, end)
                }
                if (cmd == "sensor") {
                    Map jsonData = (HashMap) resp.json
                    refreshSensorData(jsonData)
                } else if (cmd == "sensors/getForUser") {
                    int nSensors = resp.json.size
                    logNet "found ${nSensors} sensors for this user"
                    for (sensorJson in resp.json) {
                        Map sensorData = (HashMap) sensorJson
                        logTrace "${sensorData}"
                        refreshSensorData(sensorData)
                    }
                } else {
                    logWarn "Unhandled Command: '${data.cmd}'"
                }
            }
        } else {
            pollFailed("HTTP ${resp.getStatus()} for '${data.cmd}'")
            return
        }
    } catch (Exception e) {
        pollFailed("cannot process response: ${e.message}")
        return
    }
    pollSucceeded()
}

// --- Outage handling ---

private void pollFailed(String msg) {
    long t = now()
    int n = ((state.pollFailures ?: 0) as int) + 1
    state.pollFailures = n
    if (n == 1) state.pollFailingSince = t
    long since = state.pollFailingSince as long
    if (n < FAILURE_ERROR_THRESHOLD) {
        logWarn "poll failed (${n}/${FAILURE_ERROR_THRESHOLD}): ${msg}"
    } else if (n == FAILURE_ERROR_THRESHOLD) {
        logError "VisiblAir unreachable since ${new Date(since).format('yyyy-MM-dd HH:mm', location.timeZone)}: ${msg}"
        state.lastOutageReminder = t
        sendEvent(name: "healthStatus", value: "offline", descriptionText: "${device.displayName} is offline: VisiblAir unreachable")
    } else if (t - ((state.lastOutageReminder ?: 0L) as long) >= OUTAGE_REMINDER_MS) {
        logWarn "VisiblAir still unreachable after ${formatDuration(t - since)} (${n} polls failed): ${msg}"
        state.lastOutageReminder = t
    } else {
        logDebug "poll failed (${n}): ${msg}"
    }
}

private void pollSucceeded() {
    int n = (state.pollFailures ?: 0) as int
    String recovery = null
    if (n >= FAILURE_ERROR_THRESHOLD) {
        recovery = "VisiblAir back after ${formatDuration(now() - (state.pollFailingSince as long))} (${n} polls failed)"
        logInfo recovery
    } else if (n > 0) {
        logDebug "poll recovered after ${n} failed"
    }
    state.remove("pollFailures")
    state.remove("pollFailingSince")
    state.remove("lastOutageReminder")
    sendEvent(name: "healthStatus", value: "online", descriptionText: "${device.displayName} is online: ${recovery ?: 'reporting'}")
}

private static String formatDuration(long ms) {
    long minutes = ms.intdiv(60000L)
    if (minutes < 60) return "${minutes} min"
    return "${minutes.intdiv(60L)} h ${minutes % 60} min"
}


void arbitraryGet(String command) {
    getDeviceValuesFromAPI(command)
}


void processPutRequest_async(response, data) {
    try {
        if (response.hasError()) {
            logError "HTTP error in PUT: ${response.getErrorMessage()}"
            return
        }

        logTrace "${response.properties} - ${data} - ${response.getStatus()}"

        if (response.getStatus() == 200) {
            logNet "Command successful: '${data}'"
        } else {
            logWarn "PUT command '${data.cmd}' returned HTTP ${response.getStatus()}"
        }
    } catch (Exception e) {
        logError "processPutRequest_async - ${e.message}"
    }
}

void callPutRequest(String command) {
    // uuid goes via the query map, not inline in the URI: 2.5.1.x asynchttpPut drops
    // an inline URI query string. (No security here — no token required.)
    Map requestParams = [
        uri: "${constVisiblairURL}/firmware/${command}",
        query: [uuid: uuid],
        headers: [
            requestContentType: 'application/json',
            contentType: 'application/json'
        ],
        timeout: HTTP_TIMEOUT
    ]

    asynchttpPut("processPutRequest_async", requestParams, [cmd: command])
}

void reboot() {
    logDebug "Reboot requested"
    callPutRequest("flagRebootRequested")
}

void calibrate() {
    logDebug "Calibration requested"
    callPutRequest("flagCalibrationRequested")
}

void updateFirmware() {
    logDebug "Firmware update check requested"
    callPutRequest("flagFirmwareUpdate")
}

void resetWifiSettings() {
    logDebug "Factory reset requested"
    callPutRequest("flagFactoryReset")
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
 * Sample response JSON
 *
 * {"uuid":"XX:XX:XX:XX:XX:XX",
    "lastSeenTimeStamp":"2022-12-11 11:59:15",
    "associatedUserID":000,
    "description":"PJ bureau",
    "tags":"",
    "tagsBadges":"",
    "readOnly":false,
    "lastSampleTimeStamp":"2022-12-11 11:59:15",
    "lastSampleCo2":"644",
    "lastSampleHumidity":"41",
    "lastSampleTemperature":"17.6",
    "lastSampleCcsEco2":"0",
    "lastSampleCcsTvoc":"0",
    "lastSampleCcsTemp":"0",
    "viewToken":"0f1bd080",
    "rebootRequested":false,
    "firmwareUpgradeRequested":false,
    "forcedFirmwareUpgradeRequested":false,
    "firmwareVersion":"1.10.0",
    "latestFirmwareVersion":"",
    "co2Offset":"0",
    "temperatureOffset":"0",
    "humidityOffset":"0",
    "calibrationRequested":false,
    "calibrationCO2Level":"415",
    "lastCalibration":"2022-06-10 11:51:27",
    "factoryResetRequested":false,
    "email":{"String":"","Valid":false},
    "tz":"America/New_York",
    "language":"fr",
    "model":"C",
    "modelVersion":"1",
    "delegateAccounts":"",
    "audibleAlertLevel":"0",
    "displayRefresh":"4",
    "sampleRate":"900",
    "temperatureUnit":"C",
    "lowCO2LimitEnabled":false
 *  }
 */

// Firmware and model are device metadata: data values survive a driver switch, which clears
// state. Also drops the state key earlier versions wrote.
private void setMetadata(String key, Object value) {
    state.remove(key)
    if (value != null) device.updateDataValue(key, value.toString())
}
