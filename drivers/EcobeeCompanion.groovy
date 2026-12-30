// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/**
 *  Ecobee Companion Driver
 *
 *  Advanced Ecobee thermostat control via API - companion to Hubitat's built-in integration
 *
 *  Provides features not available in the built-in integration:
 *  - Comfort setting temperature management
 *  - Vacation creation/deletion
 *  - Schedule time manipulation
 *  - Current state and sensor data
 *  - Weather forecasts
 */

import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap
import groovy.transform.CompileStatic
import groovy.transform.Field
import groovy.json.JsonOutput

metadata {
    definition(
        name: "Ecobee Companion",
        namespace: "iamtrep",
        author: "pj",
        description: "Advanced Ecobee thermostat control via OAuth API",
        // A command and the scheduled poll can both refresh the OAuth token with the same
        // refresh token; Ecobee rotates it, so the loser's write would store a dead token.
        singleThreaded: true,
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/drivers/EcobeeCompanion.groovy"
    ) {
        capability "Actuator"
        capability "Configuration"
        capability "Refresh"
        capability "TemperatureMeasurement"
        capability "RelativeHumidityMeasurement"
        capability "Thermostat"

        command "connect", [[name: "Initiate OAuth connection"]]
        command "authorize", [[name: "Complete OAuth after authorizing PIN on ecobee.com"]]
        command "listThermostats", [[name: "List all thermostats on account"]]
        command "listComfortSettings", [[name: "List all comfort settings"]]
        command "setComfortTemperature", [
            [name: "comfortName", type: "STRING", description: "Comfort setting name (e.g., Home, Away, Sleep)"],
            [name: "heatTemp", type: "NUMBER", description: "Heat setpoint in °C"],
            [name: "coolTemp", type: "NUMBER", description: "Cool setpoint in °C (optional)"]
        ]
        command "listVacations", [[name: "List all scheduled vacations"]]
        command "createVacation", [
            [name: "name", type: "STRING", description: "Vacation name"],
            [name: "startDateTime", type: "STRING", description: "Start date/time (yyyy-MM-dd HH:mm)"],
            [name: "endDateTime", type: "STRING", description: "End date/time (yyyy-MM-dd HH:mm)"],
            [name: "heatTemp", type: "NUMBER", description: "Heat setpoint in °C"],
            [name: "coolTemp", type: "NUMBER", description: "Cool setpoint in °C"],
            [name: "fanMode", type: "STRING", description: "Fan mode: auto or on (optional, default: auto)"]
        ]
        command "deleteVacation", [
            [name: "name", type: "STRING", description: "Vacation name to delete"]
        ]
        command "listThermostatSchedule", [
            [name: "day", type: "ENUM", required: true, constraints: ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"], description: "Day of week"]
        ]
        command "setThermostatScheduleTime", [
            [name: "day", type: "ENUM", required: true, constraints: ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"], description: "Day of week"],
            [name: "comfortName", type: "STRING", description: "Comfort setting name (e.g., Home, Away, Sleep)"],
            [name: "currentTime", type: "ENUM", constraints: ["00:00", "00:30", "01:00", "01:30", "02:00", "02:30", "03:00", "03:30", "04:00", "04:30", "05:00", "05:30", "06:00", "06:30", "07:00", "07:30", "08:00", "08:30", "09:00", "09:30", "10:00", "10:30", "11:00", "11:30", "12:00", "12:30", "13:00", "13:30", "14:00", "14:30", "15:00", "15:30", "16:00", "16:30", "17:00", "17:30", "18:00", "18:30", "19:00", "19:30", "20:00", "20:30", "21:00", "21:30", "22:00", "22:30", "23:00", "23:30"], description: "Current time"],
            [name: "newTime", type: "ENUM", constraints: ["00:00", "00:30", "01:00", "01:30", "02:00", "02:30", "03:00", "03:30", "04:00", "04:30", "05:00", "05:30", "06:00", "06:30", "07:00", "07:30", "08:00", "08:30", "09:00", "09:30", "10:00", "10:30", "11:00", "11:30", "12:00", "12:30", "13:00", "13:30", "14:00", "14:30", "15:00", "15:30", "16:00", "16:30", "17:00", "17:30", "18:00", "18:30", "19:00", "19:30", "20:00", "20:30", "21:00", "21:30", "22:00", "22:30", "23:00", "23:30"], description: "New time"]
        ]
        command "getCurrentState", [[name: "Get current temperature, humidity, and HVAC state"]]
        command "getWeatherForecast", [[name: "Get weather forecast"]]
        command "listSensors", [[name: "List all sensors with current readings"]]
        command "refreshToken", [[name: "Manually refresh OAuth token"]]

        // Custom attributes (not provided by standard capabilities)
        attribute "connectionStatus", "string"
        attribute "healthStatus", "enum", ["online", "offline"]
        attribute "currentProgram", "string"
        attribute "holdStatus", "string"
        attribute "holdClimate", "string"
        attribute "holdEndTime", "string"
        attribute "outdoorTemperature", "number"
        attribute "weatherCondition", "string"
        attribute "hvacMode", "string"
    }

    preferences {
        input name: "apiKey", type: "password", title: state.apiKeyEnc ? "Ecobee API Key (stored ${state.apiKeyHint ?: ""}, enter only to change it)" : "Ecobee API Key",
              required: !hasSecret("apiKey", "apiKey")
        if (state.thermostats && !state.thermostats.isEmpty()) {
            input name: "thermostatId", type: "enum", title: "Thermostat",
                  options: state.thermostats.collectEntries { id, info -> [(id): info.name] },
                  required: true
        }
        input name: "pollInterval", type: "number", title: "Polling interval (minutes)", description: "How often to refresh thermostat state (1-30 minutes)", range: "1..30", defaultValue: 5, required: true
        input name: "encryptSecrets", type: "bool", title: "Store the API key and tokens encrypted", description: encryptSecretsHelp(), defaultValue: true
        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
        if (debugEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
        }
    }
}

@Field static final String CODE_VERSION = "0.2.0"

// Decrypted API key and tokens, kept in memory only (shared/secret-store-driver.groovy)
@Field static final ConcurrentHashMap<String, List<String>> SECRET_CACHE = new ConcurrentHashMap<>()
// The PIN flow's authorization code, by device id, from connect() to authorize(); memory only.
// The PIN expires in minutes, and a reboot in between means running connect() again.
@Field static final ConcurrentHashMap<String, String> PIN_CODES = new ConcurrentHashMap<>()
// The last runtime.lastStatusModified seen, by device id; memory only. It moves when the
// thermostat posts its runtime, so a poll that finds it unmoved is a repeat of held values.
// Empty after a reboot or code push, which makes the next poll count as a report.
@Field static final ConcurrentHashMap<String, String> LAST_REPORT = new ConcurrentHashMap<>()

// OAuth and API endpoints
@Field static final String ECOBEE_API_BASE= "https://api.ecobee.com"

// Static mappings
@Field static final Map<String, Integer> SCHEDULE_DAYS_INDEX = [
    monday: 0,
    tuesday: 1,
    wednesday: 2,
    thursday: 3,
    friday: 4,
    saturday: 5,
    sunday: 6
].asImmutable()

@Field static final int SCHEDULE_BLOCKS_PER_DAY = 48
@Field static final int SCHEDULE_MINUTES_PER_BLOCK = 30

// Token and timeout configuration
@Field static final long TOKEN_REFRESH_BUFFER_MS = 325782L  // Refresh 5.5 minutes before expiry
@Field static final int DEBUG_LOG_TIMEOUT_SECONDS = 1800    // Auto-disable debug logging after 30 minutes

// Failed polls log at warn until this many in a row, then once at error, then at
// warn every OUTAGE_REMINDER_MS until a poll succeeds.
@Field static final int FAILURE_ERROR_THRESHOLD = 3
@Field static final long OUTAGE_REMINDER_MS = 3_600_000L
// Longest Retry-After honored, so a bad header can't stop polling for good.
@Field static final long RETRY_AFTER_MAX_MS = 3_600_000L


@Field static final Map VALID_FAN_MODES = [
    auto: "auto",
    on: "on",
    circulate: "circulate"
]

// HE-canonical thermostatMode -> Ecobee hvacMode wire value.
// Ecobee uses "auxHeatOnly"; HE's Thermostat capability uses "emergency heat".
@Field static final Map HE_TO_ECOBEE_MODE = [
    "auto": "auto",
    "cool": "cool",
    "heat": "heat",
    "off": "off",
    "emergency heat": "auxHeatOnly"
]

// ========================================
// Lifecycle Methods
// ========================================

void installed() {
    sendEvent(name: "connectionStatus", value: "disconnected", descriptionText: "${device.displayName} is disconnected")
    initialize()
}

void updated() {
    unschedule()
    initialize()
}

void uninstalled() {
    forgetSecrets()
    PIN_CODES.remove(device.id.toString())
    LAST_REPORT.remove(device.id.toString())
}

// Convergence point for install and save. The poll is a cron schedule, which survives a
// reboot, so hub start needs nothing here.
void initialize() {
    checkVersion(false)
    storeApiKeyAndTokens()
    configure()
    if (location.temperatureScale == "F") {
        logWarn "The hub uses °F, but this driver sends and reports every temperature and setpoint in °C"
    }
    if (debugEnable || traceEnable) runIn(DEBUG_LOG_TIMEOUT_SECONDS, "logsOff")
    // Without a thermostat every poll would only log an error.
    if (thermostatId) {
        schedulePolling()
    } else {
        logSched "Polling not scheduled: no thermostat selected"
    }
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    configure()
}

void configure() {
    sendEvent(name: "supportedThermostatFanModes", value: JsonOutput.toJson(VALID_FAN_MODES.values()))
    sendEvent(name: "supportedThermostatModes", value: JsonOutput.toJson(HE_TO_ECOBEE_MODE.keySet().toList()))
}

void refresh() {
    checkVersion()
    pollState()
}

// A push doesn't run updated(); re-run it so the poll schedule matches the new code.
private void checkVersion(boolean reinit = true) {
    if (state.version != CODE_VERSION) {
        // 0.1.3 and earlier copied the full API payloads into state on every poll.
        state.remove("thermostatRuntime")
        state.remove("thermostatWeather")
        // 0.1.5 and earlier kept the PIN flow's code in state.
        state.remove("ecobeeAuthToken")
        // The version is recorded by initialize(), so a lost re-init job is scheduled again by a later poll.
        if (!reinit) {
            logVer "New version: ${CODE_VERSION} (was: ${state.version})"
            state.version = CODE_VERSION
            state.remove("reinitArmedAt")
        } else if (now() - ((state.reinitArmedAt ?: 0L) as long) >= 60000L) {
            state.reinitArmedAt = now()
            runIn(1, "updated", [misfire: "ignore"])
        }
    }
}

// The API key and tokens are kept encrypted with the hub's key unless encryptSecrets is off, so the
// device's preferences and state don't show them. A hub migration loses the key: turn encryption
// off before one, or enter the API key and run connect() again after it.
private void storeTokens(String access, String refresh) {
    writeSecret("accessToken", access)
    writeSecret("refreshToken", refresh)
}

// The API key is typed into a preference, then kept encrypted (0.1.5 and earlier left it in the
// preference). Runs on every save, so a newly entered key replaces the stored one. The page shows
// it masked with its last 4 characters (state.apiKeyHint), as WordPress shows API keys, so you can
// tell which key is stored; 0.1.6 stored no hint, so one is added once. Also encrypts the plain
// tokens 0.1.1 and earlier stored.
private void storeApiKeyAndTokens() {
    String typed = device.getSetting("apiKey") as String
    storeSecrets([apiKey: "apiKey", accessToken: null, refreshToken: null])
    if (typed) {
        state.apiKeyHint = maskKey(typed)
    } else if (!state.apiKeyHint && hasSecret("apiKey", "apiKey")) {
        String key = readSecret("apiKey", "apiKey")
        if (key) state.apiKeyHint = maskKey(key)
    }
}

private static String maskKey(String key) {
    String bullets = "•" * 8
    return key.length() < 16 ? bullets : bullets + key.substring(key.length() - 4)
}

private String apiKeyValue() {
    return readSecret("apiKey", "apiKey")
}

// The error fields of an Ecobee reply, never the whole body: a token reply carries tokens.
private static String errorSummary(data) {
    if (!(data instanceof Map)) return "(no JSON body)"
    if (data.error) return "${data.error}${data.error_description ? ': ' + data.error_description : ''}"
    if (data.status instanceof Map) return "${data.status.code}: ${data.status.message}"
    return "(no error field)"
}

// ========================================
// OAuth Flow
// ========================================

void connect() {
    if (!apiKeyValue()) {
        logError "API Key not configured"
        sendEvent(name: "connectionStatus", value: "error", descriptionText: "${device.displayName} Error: No API Key")
        return
    }

    // Wipe any prior OAuth state so a fresh PIN flow doesn't collide with stale tokens/selection.
    storeTokens(null, null)
    state.remove('tokenExpiry')
    state.remove('thermostats')

    Map params = [
        uri: "${ECOBEE_API_BASE}/authorize",
        query: [
            response_type: "ecobeePin",
            client_id: apiKeyValue(),
            scope: "smartWrite"
        ],
        contentType: "application/json",
        timeout: 15
    ]

    try {
        httpGet(params) { response ->
            int status = response.status
            if (status < 200 || status >= 300) {
                logWarn "connect() non-success status=${status} error=${errorSummary(response.data)}"
                return
            }
            Map data = response.data
            PIN_CODES.put(device.id.toString(), data.code as String)
            state.pinExpires = pinExpiryMs(now(), data.expires_in)

            logInfo "PIN: ${data.ecobeePin} (expires in ${data.expires_in} min)"
            logInfo "Authorize at ecobee.com, then run authorize() to complete setup"

            sendEvent(name: "connectionStatus", value: "pending", descriptionText: "${device.displayName} Waiting for PIN authorization: ${data.ecobeePin}")
        }
    } catch (e) {
        Integer status = e.response?.status as Integer
        String oauthError = e.response?.data?.error?.toString()
        if (status != null && status >= 400 && status < 500) {
            logError "connect() client error status=${status} oauth=${oauthError} msg=${e.message}"
            sendEvent(name: "connectionStatus", value: "error", descriptionText: "${device.displayName} Error: ${oauthError ?: e.message}")
        } else {
            logWarn "connect() transient failure status=${status} msg=${e.message}"
        }
    }
}

void authorize() {
    if (!PIN_CODES.get(device.id.toString())) {
        logError "No authorization token. Call connect() first"
        return
    }

    if (!state.pinExpires || now() > state.pinExpires) {
        logError "PIN expired. Call connect() again"
        sendEvent(name: "connectionStatus", value: "error", descriptionText: "${device.displayName} Error: PIN expired")
        return
    }

    Map params = [
        uri: "${ECOBEE_API_BASE}/token",
        query: [
            grant_type: "ecobeePin",
            code: PIN_CODES.get(device.id.toString()),
            client_id: apiKeyValue()
        ],
        contentType: "application/json",
        timeout: 15
    ]

    try {
        httpPost(params) { response ->
            int status = response.status
            if (status < 200 || status >= 300) {
                logWarn "authorize() non-success status=${status} error=${errorSummary(response.data)}"
                return
            }
            Map data = response.data
            storeTokens(data.access_token as String, data.refresh_token as String)
            state.tokenExpiry = now() + (data.expires_in * 1000)

            PIN_CODES.remove(device.id.toString())
            state.remove('interval')
            state.remove('pinExpires')

            logInfo "Authorization successful"
            state.remove("authFailed")
            sendEvent(name: "connectionStatus", value: "connected")
            listThermostats()
        }
    } catch (e) {
        Integer status = e.response?.status as Integer
        String oauthError = e.response?.data?.error?.toString()
        if (status != null && status >= 400 && status < 500) {
            switch (oauthError) {
                case "authorization_pending":
                    logInfo "authorize() still waiting for PIN entry at ecobee.com"
                    break
                case "slow_down":
                    logWarn "authorize() polling too fast — back off before retrying"
                    break
                case "invalid_grant":
                case "expired_token":
                    logError "authorize() PIN expired (${oauthError}) — call connect() to get a new PIN"
                    sendEvent(name: "connectionStatus", value: "error", descriptionText: "${device.displayName} Error: PIN expired (${oauthError})")
                    break
                default:
                    logError "authorize() client error status=${status} oauth=${oauthError} msg=${e.message}"
                    sendEvent(name: "connectionStatus", value: "error", descriptionText: "${device.displayName} Error: ${oauthError ?: e.message}")
            }
        } else {
            logWarn "authorize() transient failure status=${status} msg=${e.message}"
        }
    }
}

// quiet: the scheduled poll counts a transient failure itself, so it is not logged here.
Boolean refreshToken(boolean quiet = false) {
    checkVersion()
    String refresh = readSecret("refreshToken")
    if (!refresh) {
        state.lastTokenError = "not authorized"
        if (!quiet) logWarn "Not authorized — run connect() to start OAuth"
        return false
    }

    Map params = [
        uri: "${ECOBEE_API_BASE}/token",
        query: [
            grant_type: "refresh_token",
            refresh_token: refresh,
            client_id: apiKeyValue()
        ],
        contentType: "application/json",
        timeout: 15
    ]

    Boolean success = false
    try {
        httpPost(params) { response ->
            int status = response.status
            if (status < 200 || status >= 300) {
                state.lastTokenError = "status=${status}"
                if (!quiet) logWarn "Token refresh non-success status=${status} error=${errorSummary(response.data)}"
                return
            }
            Map data = response.data
            storeTokens(data.access_token as String, data.refresh_token as String)
            state.tokenExpiry = now() + (data.expires_in * 1000)
            state.remove("authFailed")

            logNet "Token refreshed"
            sendEvent(name: "connectionStatus", value: "connected", descriptionText: "${device.displayName} is connected")
            success = true
        }
    } catch (e) {
        Integer status = e.response?.status as Integer
        String oauthError = e.response?.data?.error?.toString()
        if (status != null && status >= 400 && status < 500 && oauthError in ["invalid_grant", "invalid_client"]) {
            // Polling pauses until connect()/authorize() succeeds, so this logs once.
            logError "Token refresh auth failure status=${status} oauth=${oauthError} — re-authorization required; polling paused"
            state.authFailed = true
            state.lastTokenError = "re-authorization required (${oauthError})"
            sendEvent(name: "connectionStatus", value: "error", descriptionText: "${device.displayName} re-authorization required (${oauthError})")
            setHealth("offline", "re-authorization required")
        } else {
            state.lastTokenError = "status=${status} oauth=${oauthError} msg=${e.message}"
            if (!quiet) logWarn "Token refresh transient failure status=${status} oauth=${oauthError} msg=${e.message}"
        }
    }
    return success
}

Boolean checkAndRefreshToken(boolean quiet = false) {
    if (!state.tokenExpiry || now() >= ((state.tokenExpiry as Long) - TOKEN_REFRESH_BUFFER_MS)) {
        return refreshToken(quiet)
    }
    return true
}

// ========================================
// Discovery Methods
// ========================================

List<Map> listThermostats() {
    Map queryData = [
        json: JsonOutput.toJson([
            selection: [
                selectionType: "registered",
                selectionMatch: "",
                includeProgram: false
            ]
        ])
    ]

    Map data = callEcobeeApi("GET", "/1/thermostat", queryData)
    if (!data?.thermostatList) {
        logError "Could not retrieve thermostat list"
        return []
    }

    List<Map> thermostats = data.thermostatList
    logInfo "Found ${thermostats.size()} thermostat(s)"

    Map<String, Map> discovered = [:]
    thermostats.each { Map t ->
        String id = t.identifier?.toString()
        discovered[id] = [name: t.name?.toString(), model: t.modelNumber?.toString()]
        logInfo "  ${t.name} (${t.modelNumber}) — ID: ${id}"
    }
    state.thermostats = discovered

    if (thermostats.size() == 1) {
        String onlyId = thermostats[0].identifier?.toString()
        device.updateSetting("thermostatId", [type: "enum", value: onlyId])
        logInfo "Auto-selected the only thermostat: ${discovered[onlyId].name}"
    }

    return thermostats
}

List<Map> listComfortSettings() {
    Map thermostat = getThermostat()
    if (!thermostat) return []

    List<Map> climates = thermostat.program.climates
    logInfo "Found ${climates.size()} comfort setting(s)"
    climates.each { Map c ->
        BigDecimal heatC = ecobeeToCelsius(c.heatTemp)
        BigDecimal coolC = ecobeeToCelsius(c.coolTemp)
        logInfo "  ${c.name}: Heat ${heatC}°C, Cool ${coolC}°C (${c.climateRef})"
    }

    return climates
}

// ========================================
// Ecobee API Methods
// ========================================

// err: when given (the scheduled poll), failures are recorded in err.msg for the
// caller's failure count. Otherwise (user commands) they are logged here.
private Map callEcobeeApi(String method, String path, Map queryParams = null, Map bodyData = null, int attempt = 0, Map err = null) {
    checkVersion()
    boolean quiet = err != null
    if (!checkAndRefreshToken(quiet)) {
        if (quiet) err.msg = "token refresh failed: ${state.lastTokenError}"
        else logError "Cannot call API: token refresh failed"
        return null
    }

    Map headers = [Authorization: "Bearer ${readSecret("accessToken")}"]
    if (bodyData) headers["Content-Type"] = "application/json"

    Map params = [
        uri: "${ECOBEE_API_BASE}${path}",
        headers: headers,
        contentType: "application/json",
        timeout: 15
    ]

    if (queryParams) params.query = queryParams
    if (bodyData) params.body = JsonOutput.toJson(bodyData)

    try {
        Map result = null
        Closure handler = { response ->
            int status = response.status
            if (status < 200 || status >= 300) {
                String m = "Ecobee API non-success [${method} ${path}] status=${status} error=${errorSummary(response.data)}"
                if (quiet) err.msg = m
                else logWarn m
                return
            }
            Map data = response.data
            Integer ecobeeCode = data?.status?.code as Integer
            if (ecobeeCode != null && ecobeeCode != 0) {
                String m = "Ecobee app-level error [${method} ${path}] code=${ecobeeCode} msg=${data?.status?.message}"
                if (quiet) err.msg = m
                else logWarn m
                return
            }
            result = data
        }
        if (method == "GET") {
            httpGet(params, handler)
        } else if (method == "POST") {
            httpPost(params, handler)
        }
        return result
    } catch (e) {
        Integer status = e.response?.status as Integer
        if (status == 401 && attempt == 0) {
            logWarn "Token invalid, refreshing..."
            if (refreshToken(quiet)) {
                return callEcobeeApi(method, path, queryParams, bodyData, attempt + 1, err)
            }
        }
        noteRetryAfter(e.response)
        String m = "Ecobee API failed [${method} ${path}] status=${status} msg=${e.message}"
        if (quiet) err.msg = m
        else logError m
        return null
    }
}

Map getThermostat() {
    Map thermostat = fetchThermostatData()
    if (!thermostat) {
        logError "Could not retrieve thermostat data"
    }
    return thermostat
}

Boolean updateThermostat(Map thermostat) {
    if (!requireThermostatId()) return false

    Map body = [
        selection: [
            selectionType: "thermostats",
            selectionMatch: thermostatId
        ],
        thermostat: thermostat
    ]

    return callEcobeeApi("POST", "/1/thermostat", null, body) != null
}

// ========================================
// Comfort Setting Management
// ========================================

void setComfortTemperature(String comfortName, heatTemp, coolTemp = null) {
    if (heatTemp == null) {
        logError "Heat temperature is required"
        return
    }

    if (coolTemp != null) {
        BigDecimal heatC = (heatTemp instanceof String) ? heatTemp.toBigDecimal() : (heatTemp as BigDecimal)
        BigDecimal coolC = (coolTemp instanceof String) ? coolTemp.toBigDecimal() : (coolTemp as BigDecimal)
        if (heatC >= coolC) {
            logError "Heat temp must be less than cool temp"
            return
        }
    }

    Map thermostat = getThermostat()
    if (!thermostat) return

    Map climate = thermostat.program.climates.find { it.name == comfortName }
    if (!climate) {
        logError "Comfort setting '${comfortName}' not found"
        return
    }

    climate.heatTemp = celsiusToEcobee(heatTemp)
    if (coolTemp != null) {
        climate.coolTemp = celsiusToEcobee(coolTemp)
    }

    if (updateThermostat([program: thermostat.program])) {
        logCmd "Updated ${comfortName}: Heat ${heatTemp}°C" + (coolTemp ? ", Cool ${coolTemp}°C" : "")
        state.lastUpdate = new Date().format("yyyy-MM-dd HH:mm:ss")
    } else {
        logError "Failed to update ${comfortName}"
    }
}

// ========================================
// Vacation Management
// ========================================

List<Map> listVacations() {
    Map thermostat = getThermostat()
    if (!thermostat) return []

    List<Map> vacations = (thermostat.events ?: []).findAll { it.type == "vacation" }

    if (vacations.size() == 0) {
        logInfo "No vacations scheduled"
        return []
    }

    logInfo "Found ${vacations.size()} vacation(s)"
    vacations.each { Map v ->
        BigDecimal heatC = ecobeeToCelsius(v.heatHoldTemp)
        BigDecimal coolC = ecobeeToCelsius(v.coolHoldTemp)
        logInfo "  ${v.name}: ${v.startDate} ${v.startTime} to ${v.endDate} ${v.endTime}, Heat ${heatC}°C, Cool ${coolC}°C, Fan ${v.fan}"
    }

    return vacations
}

void createVacation(String name, String startDateTime, String endDateTime, heatTemp, coolTemp, String fanMode = "auto") {
    Map<String, String> startParts = parseDateTime(startDateTime)
    Map<String, String> endParts = parseDateTime(endDateTime)

    if (!startParts || !endParts) {
        logError "Invalid date/time format. Use: yyyy-MM-dd HH:mm"
        return
    }

    try {
        Date startDate = Date.parse("yyyy-MM-dd HH:mm:ss", "${startParts.date} ${startParts.time}")
        Date endDate = Date.parse("yyyy-MM-dd HH:mm:ss", "${endParts.date} ${endParts.time}")
        if (endDate <= startDate) {
            logError "End date/time must be after start date/time"
            return
        }
    } catch (Exception e) {
        logError "Error validating dates: ${e.message}"
        return
    }

    if (heatTemp == null || coolTemp == null) {
        logError "Both heat and cool temperatures are required"
        return
    }

    BigDecimal heatC = (heatTemp instanceof String) ? heatTemp.toBigDecimal() : (heatTemp as BigDecimal)
    BigDecimal coolC = (coolTemp instanceof String) ? coolTemp.toBigDecimal() : (coolTemp as BigDecimal)
    if (heatC >= coolC) {
        logError "Heat temp must be less than cool temp"
        return
    }

    Map thermostat = getThermostat()
    if (!thermostat) return

    if (thermostat.events?.find { it.type == "vacation" && it.name == name }) {
        logError "Vacation '${name}' already exists"
        return
    }

    Map vacation = [
        name: name,
        type: "vacation",
        running: false,
        startDate: startParts.date,
        startTime: startParts.time,
        endDate: endParts.date,
        endTime: endParts.time,
        isOccupied: false,
        isCoolOff: false,
        isHeatOff: false,
        coolHoldTemp: celsiusToEcobee(coolTemp),
        heatHoldTemp: celsiusToEcobee(heatTemp),
        fan: fanMode
    ]

    if (sendFunction([type: "createVacation", params: vacation])) {
        logCmd "Created vacation '${name}'"
        state.lastUpdate = new Date().format("yyyy-MM-dd HH:mm:ss")
    } else {
        logError "Failed to create vacation '${name}'"
    }
}

void deleteVacation(String name) {
    Map thermostat = getThermostat()
    if (!thermostat) return

    if (!thermostat.events?.find { it.type == "vacation" && it.name == name }) {
        logError "Vacation '${name}' not found"
        return
    }

    if (sendFunction([type: "deleteVacation", params: [name: name]])) {
        logCmd "Deleted vacation '${name}'"
        state.lastUpdate = new Date().format("yyyy-MM-dd HH:mm:ss")
    } else {
        logError "Failed to delete vacation '${name}'"
    }
}

// ========================================
// Schedule Management
// ========================================

List<Map> listThermostatSchedule(String day) {
    // The device page sends null when no day is picked, required or not
    if (!day) day = todayScheduleDay()
    if (!validateDayParameter(day)) return []

    Map thermostat = getThermostat()
    if (!thermostat) return []

    Integer dayIndex = dayNameToIndex(day)
    List scheduleBlocks = thermostat.program.schedule[dayIndex]
    if (!scheduleBlocks) {
        logError "No schedule found for ${day}"
        return []
    }

    Map<String, String> climates = thermostat.program.climates.collectEntries { [(it.climateRef): it.name] }

    logInfo "Schedule for ${day}"
    List<Map> transitions = []
    String lastClimate = null
    for (int i = 0; i < scheduleBlocks.size(); i++) {
        String climate = scheduleBlocks[i]
        if (climate != lastClimate) {
            Integer hours = i.intdiv(2)
            Integer minutes = (i % 2) * 30
            String timeStr = String.format("%02d:%02d", hours, minutes)
            String climateName = climates[climate] ?: climate
            logInfo "  ${timeStr}: ${climateName}"

            transitions << [
                time: timeStr,
                climateRef: climate,
                climateName: climateName
            ]
            lastClimate = climate
        }
    }

    return transitions
}

void setThermostatScheduleTime(String day, String comfortName, String currentTime, String newTime) {
    if (!validateDayParameter(day)) return

    Map thermostat = getThermostat()
    if (!thermostat) return

    Map program = thermostat.program
    Map climate = program.climates.find { it.name == comfortName }
    if (!climate) {
        logError "Comfort setting '${comfortName}' not found"
        return
    }
    String climateRef = climate.climateRef

    Integer currentBlock = timeToBlockIndex(currentTime)
    Integer newBlock = timeToBlockIndex(newTime)

    if (currentBlock == null || newBlock == null) {
        logError "Invalid time format. Use HH:mm on 30-minute boundaries (XX:00 or XX:30)"
        return
    }

    if (currentBlock == newBlock) {
        logInfo "Time is already ${currentTime}, no change needed"
        return
    }

    Integer dayIndex = dayNameToIndex(day)
    List scheduleBlocks = program.schedule[dayIndex]

    if (scheduleBlocks[currentBlock] != climateRef) {
        logError "No ${comfortName} schedule entry at ${currentTime} on ${day}"
        return
    }

    if (currentBlock > 0 && scheduleBlocks[currentBlock - 1] == climateRef) {
        logError "${comfortName} doesn't start at ${currentTime}"
        return
    }

    String previousClimate = (currentBlock > 0) ? scheduleBlocks[currentBlock - 1] : null
    String moveError = scheduleMoveError(scheduleBlocks, currentBlock, newBlock, climateRef)
    if (moveError) {
        logError "Cannot move ${comfortName} on ${day} to ${newTime}: ${moveError}"
        return
    }
    List updatedBlocks = adjustScheduleBlocks(scheduleBlocks, currentBlock, newBlock, climateRef, previousClimate)

    if (updatedBlocks == null) return

    Map updateData = [program: program]
    if (updateThermostat(updateData)) {
        logCmd "Moved ${comfortName} on ${day} from ${currentTime} to ${newTime}"
        state.lastUpdate = new Date().format("yyyy-MM-dd HH:mm:ss")
    } else {
        logError "Failed to update schedule"
    }
}

// ========================================
// Current State & Sensors
// ========================================

void getCurrentState() {
    pollState()
}

// The scheduled poll. Failures count toward one outage; see pollFailed().
private void pollState() {
    if (state.authFailed) {
        logDebug "poll skipped: re-authorization required"
        return
    }
    if (now() < ((state.pollPausedUntil ?: 0L) as long)) {
        logDebug "poll skipped: Ecobee asked to retry later"
        return
    }
    if (!requireThermostatId()) return
    Map selection = [
        selectionType: "thermostats",
        selectionMatch: thermostatId,
        includeRuntime: true,
        includeWeather: true,
        includeEquipmentStatus: true,
        includeSettings: true,
        includeProgram: true,
        includeEvents: true
    ]

    // The token refresh stays sync and serialized by singleThreaded (the refresh token rotates);
    // the poll itself is async, so commands and other callers don't wait out a slow or dead API.
    if (!checkAndRefreshToken(true)) {
        pollFailed("token refresh failed: ${state.lastTokenError}")
        return
    }
    sendPoll(selection, 0)
}

private void sendPoll(Map selection, int attempt) {
    Map params = [
        uri: "${ECOBEE_API_BASE}/1/thermostat",
        query: [json: JsonOutput.toJson([selection: selection])],
        headers: [Authorization: "Bearer ${readSecret("accessToken")}"],
        contentType: "application/json",
        timeout: 15
    ]
    asynchttpGet("pollResponse", params, [selection: selection, attempt: attempt])
}

void pollResponse(resp, Map data) {
    int status = resp.getStatus()
    if (status == 401 && (data?.attempt ?: 0) == 0) {
        logWarn "Token invalid, refreshing..."
        if (refreshToken(true)) {
            sendPoll(data.selection as Map, 1)
            return
        }
    }
    if (resp.hasError() || status < 200 || status >= 300) {
        Long retryAfter = retryAfterSeconds(resp)
        if (retryAfter) noteRetryAfterSeconds(retryAfter)
        String reason = resp.hasError() ? resp.getErrorMessage() : "status=${status}"
        pollFailed("Ecobee API failed [GET /1/thermostat] status=${status} msg=${reason}")
        return
    }
    Map json
    try {
        json = resp.getJson() as Map
    } catch (Exception e) {
        pollFailed("unreadable response: ${e.message}")
        return
    }
    Integer ecobeeCode = json?.status?.code as Integer
    if (ecobeeCode != null && ecobeeCode != 0) {
        pollFailed("Ecobee app-level error [GET /1/thermostat] code=${ecobeeCode} msg=${json?.status?.message}")
        return
    }
    Map thermostat = json?.thermostatList ? (json.thermostatList[0] as Map) : null
    if (!thermostat) {
        pollFailed("no thermostat in the response")
        return
    }
    applyPolledState(thermostat, pollSucceeded())
}

private void applyPolledState(Map thermostat, String recovery) {
    Map runtime = thermostat.runtime
    if (runtime?.connected == false) {
        setHealth("offline", "thermostat not connected to Ecobee since ${runtime.disconnectDateTime} UTC")
    } else {
        setHealth("online", recovery ?: "reporting")
    }
    Map weather = thermostat.weather

    // A moved lastStatusModified means the thermostat posted its runtime: send every value, as
    // for a device report. Otherwise the answer repeats held values: send only what changed,
    // since settings, holds and the program can change without a runtime post.
    String key = device.id.toString()
    String reportedAt = runtime?.lastStatusModified?.toString()
    String lastSeen = LAST_REPORT.get(key)
    boolean reported = runtimeReported(lastSeen, reportedAt)
    List<String> sent = []
    Closure send = { Map evt ->
        boolean out = reported ? sendNow(evt) : sendChanged(evt)
        if (out) sent << (evt.name as String)
    }

    BigDecimal tempC = ecobeeToCelsius(runtime.actualTemperature)
    send(name: "temperature", value: tempC, unit: "°C", descriptionText: "${device.displayName} temperature is ${tempC}°C")
    send(name: "humidity", value: runtime.actualHumidity, unit: "%", descriptionText: "${device.displayName} humidity is ${runtime.actualHumidity}%")

    BigDecimal heatC = ecobeeToCelsius(runtime.desiredHeat)
    BigDecimal coolC = ecobeeToCelsius(runtime.desiredCool)
    send(name: "heatingSetpoint", value: heatC, unit: "°C", descriptionText: "${device.displayName} heating setpoint is ${heatC}°C")
    send(name: "coolingSetpoint", value: coolC, unit: "°C", descriptionText: "${device.displayName} cooling setpoint is ${coolC}°C")

    // Custom hvacMode carries the Ecobee wire value as-is;
    // thermostatMode is translated to the HE-canonical value (auxHeatOnly -> "emergency heat").
    String hvacModeValue = thermostat.settings?.hvacMode?.toString() ?: "unknown"
    String thermostatModeValue = HE_TO_ECOBEE_MODE.find { k, v -> v == hvacModeValue }?.key ?: hvacModeValue
    send(name: "hvacMode", value: hvacModeValue, descriptionText: "${device.displayName} HVAC mode is set to ${hvacModeValue}")
    send(name: "thermostatMode", value: thermostatModeValue, descriptionText: "${device.displayName} thermostat mode is ${thermostatModeValue}")

    String currentProgramValue = thermostat.program?.currentClimateRef?.toString() ?: "unknown"
    send(name: "currentProgram", value: currentProgramValue, descriptionText: "${device.displayName} current program is ${currentProgramValue}")

    String operatingState = operatingStateFromEquipment(thermostat.equipmentStatus)
    send(name: "thermostatOperatingState", value: operatingState, descriptionText: "${device.displayName} thermostat operating state is ${operatingState}")

    // Weather comes from Ecobee's weather service, not the thermostat: on change only.
    if (weather?.forecasts?.size() > 0) {
        Map current = weather.forecasts[0]
        BigDecimal outdoorTempC = ecobeeToCelsius(current.temperature)
        if (sendChanged(name: "outdoorTemperature", value: outdoorTempC, unit: "°C", descriptionText: "${device.displayName} outdoor temperature is ${outdoorTempC}°C")) sent << "outdoorTemperature"
        String weatherValue = current.condition?.toString() ?: ""
        if (sendChanged(name: "weatherCondition", value: weatherValue, descriptionText: "${device.displayName} weather is ${weatherValue}")) sent << "weatherCondition"
    }

    Map activeHold = thermostat.events?.find { it.type == "hold" && it.running == true }
    if (activeHold) {
        send(name: "holdStatus", value: "active")
        send(name: "holdClimate", value: activeHold.holdClimateRef?.toString() ?: "temperature")
        send(name: "holdEndTime", value: (activeHold.endDate && activeHold.endTime) ?
            "${activeHold.endDate} ${activeHold.endTime}".toString() : "indefinite")
    } else {
        // Not "": the hub keeps the previous value as current for an empty one, so the last
        // hold's climate and end time would stay current, and every poll would differ.
        send(name: "holdStatus", value: "none")
        send(name: "holdClimate", value: "none")
        send(name: "holdEndTime", value: "none")
    }

    if (reported) LAST_REPORT.put(key, reportedAt)
    logDebug "${reported ? 'report' : 'repeat'}: lastStatusModified ${reportedAt} (was ${lastSeen}); sent ${sent ?: 'nothing'}"
    logTrace "State: ${tempC}°C, ${runtime.actualHumidity}%, Heat ${heatC}°C, Cool ${coolC}°C, ${operatingState}, ${activeHold ? 'Hold active' : 'No hold'}"

    state.lastUpdate = new Date().format("yyyy-MM-dd HH:mm:ss")
}

private boolean sendNow(Map evt) {
    if (evt.value == null) return false
    sendEvent(evt)
    return true
}

// True when the thermostat posted its runtime since the last poll: lastStatusModified
// (UTC "yyyy-MM-dd HH:mm:ss", so text order is time order) is newer than the last one seen.
// None seen yet counts as a report; a missing or unmoved time is a repeat.
@CompileStatic
private static boolean runtimeReported(String lastSeen, String reportedAt) {
    if (!reportedAt) return false
    if (!lastSeen) return true
    return reportedAt > lastSeen
}

// ========================================
// Thermostat Capability Methods
// ========================================

void setCoolingSetpoint(BigDecimal temperature) {
    logCmd "Setting cooling setpoint to ${temperature}°C"
    setHoldTemperature(null, temperature)
}

void setHeatingSetpoint(BigDecimal temperature) {
    logCmd "Setting heating setpoint to ${temperature}°C"
    setHoldTemperature(temperature, null)
}

void setThermostatMode(String mode) {
    logCmd "Setting thermostat mode to ${mode}"

    if (!HE_TO_ECOBEE_MODE.containsKey(mode)) {
        logError "Invalid thermostat mode: ${mode}. Valid modes: ${HE_TO_ECOBEE_MODE.keySet()}"
        return
    }

    if (!requireThermostatId()) return

    String ecobeeMode = HE_TO_ECOBEE_MODE[mode]
    Map bodyData = [
        selection: [
            selectionType: "thermostats",
            selectionMatch: thermostatId
        ],
        thermostat: [
            settings: [
                hvacMode: ecobeeMode
            ]
        ]
    ]

    Map data = callEcobeeApi("POST", "/1/thermostat", null, bodyData)
    if (data) {
        sendEvent(name: "thermostatMode", value: mode)
        sendEvent(name: "hvacMode", value: ecobeeMode)
        logCmd "Successfully set thermostat mode to ${mode}"
    } else {
        logError "Failed to set thermostat mode"
    }
}

void auto() {
    setThermostatMode("auto")
}

void cool() {
    setThermostatMode("cool")
}

void emergencyHeat() {
    setThermostatMode("emergency heat")
}

void heat() {
    setThermostatMode("heat")
}

void off() {
    setThermostatMode("off")
}

void setThermostatFanMode(String fanMode) {
    logCmd "Setting fan mode to ${fanMode}"

    if (!VALID_FAN_MODES.containsKey(fanMode)) {
        logError "Invalid fan mode: ${fanMode}. Valid modes: ${VALID_FAN_MODES.keySet()}"
        return
    }

    Map function = [
        type: "setHold",
        params: [
            holdType: "nextTransition",
            fan: fanMode
        ]
    ]

    if (sendFunction(function)) {
        sendEvent(name: "thermostatFanMode", value: fanMode)
        logCmd "Successfully set fan mode to ${fanMode}"
    } else {
        logError "Failed to set fan mode"
    }
}

void fanAuto() {
    setThermostatFanMode("auto")
}

void fanCirculate() {
    setThermostatFanMode("circulate")
}

void fanOn() {
    setThermostatFanMode("on")
}

// Helper method for setting temperature holds
private void setHoldTemperature(BigDecimal heatTemp, BigDecimal coolTemp, String holdType = "nextTransition") {
    Map params = [holdType: holdType]

    if (heatTemp != null) {
        params.heatHoldTemp = celsiusToEcobee(heatTemp)
    }
    if (coolTemp != null) {
        params.coolHoldTemp = celsiusToEcobee(coolTemp)
    }

    Map function = [
        type: "setHold",
        params: params
    ]

    if (sendFunction(function)) {
        if (heatTemp != null) {
            sendEvent(name: "heatingSetpoint", value: heatTemp, unit: "°C")
        }
        if (coolTemp != null) {
            sendEvent(name: "coolingSetpoint", value: coolTemp, unit: "°C")
        }
        logCmd "Successfully set temperature hold"
    } else {
        logError "Failed to set temperature hold"
    }
}

void getWeatherForecast() {
    Map selection = [selectionType: "thermostats", selectionMatch: thermostatId, includeWeather: true]
    Map thermostat = fetchThermostatData("/1/thermostat", selection)
    if (!thermostat) return

    Map weather = thermostat.weather
    if (!weather?.forecasts) {
        logError "No weather forecast available"
        return
    }

    logInfo "Weather: ${weather.weatherStation}"
    weather.forecasts.take(5).eachWithIndex { forecast, index ->
        String day = index == 0 ? "Today" : "Day ${index}"
        BigDecimal high = ecobeeToCelsius(forecast.tempHigh)
        BigDecimal low = ecobeeToCelsius(forecast.tempLow)
        String precip = forecast.pop > 0 ? ", ${forecast.pop}% precip" : ""
        logInfo "  ${day}: ${forecast.condition}, ${high}°C/${low}°C, ${forecast.relativeHumidity}%${precip}"
    }
}

List<Map> listSensors() {
    Map selection = [selectionType: "thermostats", selectionMatch: thermostatId, includeRuntime: true, includeSensors: true]
    Map thermostat = fetchThermostatData("/1/thermostat", selection)
    if (!thermostat) return []

    List<Map> sensors = thermostat.remoteSensors
    if (!sensors || sensors.size() == 0) {
        logInfo "No remote sensors found"
        return []
    }

    logInfo "Found ${sensors.size()} sensor(s)"
    sensors.each { Map sensor ->
        List<String> readings = []
        sensor.capability.each { Map cap ->
            if (cap.type == "temperature" && cap.value && cap.value != "unknown") {
                try {
                    BigDecimal tempC = ecobeeToCelsius(cap.value.toBigDecimal())
                    readings << "${tempC}°C"
                } catch (Exception e) {
                    // Skip unparseable temperature
                }
            } else if (cap.type == "occupancy" && cap.value) {
                readings << "Occ: ${cap.value}"
            } else if (cap.type == "humidity" && cap.value && cap.value != "unknown") {
                readings << "${cap.value}% RH"
            }
        }
        logInfo "  ${sensor.name} (${sensor.type}): ${readings.join(', ')}"
    }

    return sensors
}

// ========================================
// Helper Methods
// ========================================

private static BigDecimal roundTemp(BigDecimal temp) {
    return temp.setScale(1, RoundingMode.HALF_UP)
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
        logError "Ecobee API unreachable since ${formatClock(since)}: ${msg}"
        state.lastOutageReminder = t
        setHealth("offline", "Ecobee API unreachable")
    } else if (t - ((state.lastOutageReminder ?: 0L) as long) >= OUTAGE_REMINDER_MS) {
        logWarn "Ecobee API still unreachable after ${formatDuration(t - since)} (${n} polls failed): ${msg}"
        state.lastOutageReminder = t
    } else {
        logDebug "poll failed (${n}): ${msg}"
    }
}

// Returns the recovery line when this poll ends a declared outage, else null.
private String pollSucceeded() {
    int n = (state.pollFailures ?: 0) as int
    String recovery = null
    if (n >= FAILURE_ERROR_THRESHOLD) {
        recovery = "Ecobee API back after ${formatDuration(now() - (state.pollFailingSince as long))} (${n} polls failed)"
        logInfo recovery
    } else if (n > 0) {
        logDebug "poll recovered after ${n} failed"
    }
    state.remove("pollFailures")
    state.remove("pollFailingSince")
    state.remove("lastOutageReminder")
    return recovery
}

private void setHealth(String status, String reason) {
    String prev = device.currentValue("healthStatus")
    if (!sendChanged(name: "healthStatus", value: status, descriptionText: "${device.displayName} is ${status}: ${reason}")) return
    if (prev != null) {
        if (status == "offline") logWarn "offline: ${reason}"
        else logInfo "back online"
    }
}

// Honors a Retry-After in seconds by skipping polls until then.
private void noteRetryAfter(response) {
    Long secs = null
    try {
        String v = response?.getFirstHeader("Retry-After")?.getValue()
        if (v?.trim()?.isLong()) secs = v.trim().toLong()
    } catch (Exception e) {
        return
    }
    noteRetryAfterSeconds(secs)
}

// An async response carries its headers as a map.
private static Long retryAfterSeconds(resp) {
    try {
        String v = resp.getHeaders()?.find { k, val -> (k as String)?.equalsIgnoreCase("Retry-After") }?.value as String
        return v?.trim()?.isLong() ? v.trim().toLong() : null
    } catch (Exception e) {
        return null
    }
}

private void noteRetryAfterSeconds(Long secs) {
    if (secs == null || secs <= 0) return
    long ms = Math.min(secs * 1000L, RETRY_AFTER_MAX_MS)
    state.pollPausedUntil = now() + ms
    logWarn "Ecobee asked to retry after ${secs} s; polling paused until ${formatClock(now() + ms)}"
}

private String formatClock(long t) {
    return new Date(t).format("yyyy-MM-dd HH:mm", location.timeZone)
}

private static String formatDuration(long ms) {
    long minutes = ms.intdiv(60000L)
    if (minutes < 60) return "${minutes} min"
    return "${minutes.intdiv(60L)} h ${minutes % 60} min"
}

private boolean requireThermostatId() {
    if (!thermostatId) {
        logError "No thermostat selected — run listThermostats() to discover, then save preferences"
        return false
    }
    return true
}

private boolean validateDayParameter(String day) {
    if (!SCHEDULE_DAYS_INDEX.keySet().contains(day?.toLowerCase())) {
        logError "Invalid day: ${day}. Must be one of: ${SCHEDULE_DAYS_INDEX.keySet()}"
        return false
    }
    return true
}

private Map fetchThermostatData(String apiPath = "/1/thermostat", Map customSelection = null, Map err = null) {
    if (!requireThermostatId()) return null

    Map selection = customSelection != null ? customSelection : [
        selectionType: "thermostats",
        selectionMatch: thermostatId,
        includeProgram: true,
        includeEvents: true
    ]

    Map queryData = [json: JsonOutput.toJson([selection: selection])]
    Map data = callEcobeeApi("GET", apiPath, queryData, null, 0, err)
    if (data != null && !data.thermostatList && err != null) err.msg = "no thermostat in the response"
    return data?.thermostatList ? data.thermostatList[0] : null
}

// The PIN authorization response gives expires_in in minutes (the token response gives seconds).
private static long pinExpiryMs(long nowMs, Object expiresInMinutes) {
    return nowMs + ((expiresInMinutes as long) * 60000L)
}

// equipmentStatus is a CSV of running equipment (empty when idle). heatPump* and auxHeat* are space
// heating (a furnace or boiler reports auxHeat*); compCool* is cooling; compHotWater and auxHotWater
// are water heating and do not count. Tokens are matched whole, not as substrings.
private static String operatingStateFromEquipment(Object equipmentStatus) {
    List<String> tokens = (equipmentStatus?.toString() ?: "").split(",").collect { it.trim() }.findAll { it }
    if (tokens.any { it ==~ /(?:heatPump[23]?|auxHeat[123])/ }) return "heating"
    if (tokens.any { it ==~ /compCool[12]/ }) return "cooling"
    if (tokens.contains("fan")) return "fan only"
    return "idle"
}

// A move must stay inside the run being moved and the run before it. Past either end it would overwrite
// a third comfort setting or remove one from the day. Returns an error text, or null when the move is safe.
private static String scheduleMoveError(List blocks, int fromBlock, int toBlock, String climateRef) {
    if (toBlock > fromBlock) {
        int runEnd = fromBlock
        while (runEnd < blocks.size() && blocks[runEnd] == climateRef) runEnd++
        if (toBlock >= runEnd) return "it would pass the end of this comfort setting (${runEnd} blocks of 30 min into the day); change the later entry first"
    } else if (toBlock < fromBlock && fromBlock > 0) {
        String previous = blocks[fromBlock - 1] as String
        int prevStart = fromBlock - 1
        while (prevStart > 0 && blocks[prevStart - 1] == previous) prevStart--
        if (toBlock <= prevStart) return "it would pass the start of the previous comfort setting; change the earlier entry first"
    }
    return null
}

private List adjustScheduleBlocks(List blocks, Integer fromBlock, Integer toBlock, String climateRef, String previousClimate) {
    if (toBlock < fromBlock) {
        // Moving earlier: extend this climate backward
        for (int i = toBlock; i < fromBlock; i++) {
            blocks[i] = climateRef
        }
    } else if (toBlock > fromBlock) {
        // Moving later: previous climate extends into old space
        if (previousClimate == null) {
            logError "Cannot move first schedule entry later"
            return null
        }
        for (int i = fromBlock; i < toBlock; i++) {
            blocks[i] = previousClimate
        }
    }
    return blocks
}

// ========================================
// Utility Methods
// ========================================

Boolean sendFunction(Map function) {
    if (!requireThermostatId()) return false

    Map body = [
        selection: [
            selectionType: "thermostats",
            selectionMatch: thermostatId
        ],
        functions: [function]
    ]

    return callEcobeeApi("POST", "/1/thermostat", [format: "json"], body) != null
}

@CompileStatic
Map<String, String> parseDateTime(String dateTimeStr) {
    // Expected format: "yyyy-MM-dd HH:mm"
    try {
        String[] parts = dateTimeStr.split(" ")
        if (parts.size() != 2) return null

        String[] dateParts = parts[0].split("-")
        String[] timeParts = parts[1].split(":")

        if (dateParts.size() != 3 || timeParts.size() != 2) return null

        String date = "${dateParts[0]}-${dateParts[1]}-${dateParts[2]}"  // yyyy-MM-dd
        String time = "${timeParts[0]}:${timeParts[1]}:00"  // HH:mm:ss

        return [date: date, time: time]
    } catch (Exception e) {
        return null
    }
}

@CompileStatic
Integer timeToMinutes(String timeStr) {
    // Expected format: "HH:mm"
    try {
        String[] parts = timeStr.split(":")
        if (parts.size() != 2) return null

        int hours = parts[0].toInteger()
        int minutes = parts[1].toInteger()

        if (hours < 0 || hours > 23 || minutes < 0 || minutes > 59) return null

        return (hours * 60) + minutes
    } catch (Exception e) {
        return null
    }
}

@CompileStatic
Integer timeToBlockIndex(String timeStr) {
    // Expected format: "HH:mm" where minutes must be 00 or 30
    // Returns block index 0-47 (48 half-hour blocks per day)
    try {
        String[] parts = timeStr.split(":")
        if (parts.size() != 2) return null

        int hours = parts[0].toInteger()
        int minutes = parts[1].toInteger()

        if (hours < 0 || hours > 23) return null
        if (minutes != 0 && minutes != 30) return null

        return (hours * 2) + (minutes == 30 ? 1 : 0)
    } catch (Exception e) {
        return null
    }
}

@CompileStatic
String minutesToTime(Integer minutes) {
    int hours = minutes.intdiv(60).intValue()
    int mins = (minutes % 60) as Integer
    return String.format("%02d:%02d", hours, mins)
}

String todayScheduleDay() {
    // Calendar.DAY_OF_WEEK runs Sunday = 1 to Saturday = 7; the schedule starts on Monday
    int index = (Calendar.getInstance(location.timeZone).get(Calendar.DAY_OF_WEEK) + 5) % 7
    return SCHEDULE_DAYS_INDEX.find { it.value == index }.key
}

@CompileStatic
Integer dayNameToIndex(String day) {
    return SCHEDULE_DAYS_INDEX[day.toLowerCase()]
}

Integer celsiusToEcobee(def temp) {
    // Ecobee uses Fahrenheit * 10 internally
    if (temp == null) return null
    BigDecimal celsius = (temp instanceof String) ? temp.toBigDecimal() : (temp as BigDecimal)
    BigDecimal fahrenheit = celsius * 9 / 5 + 32
    return (fahrenheit * 10).setScale(0, RoundingMode.HALF_UP).intValue()
}

BigDecimal ecobeeToCelsius(def temp) {
    if (temp == null) return null
    BigDecimal fahrenheitTimes10 = (temp instanceof String) ? temp.toBigDecimal() : (temp as BigDecimal)
    BigDecimal celsius = (fahrenheitTimes10 / 10 - 32) * 5 / 9
    return roundTemp(celsius)
}

private void schedulePolling() {
    Integer interval = pollInterval as Integer
    Integer effective = interval

    if (!interval || interval < 1 || interval > 30) {
        logWarn "Polling interval ${interval} out of range (1..30) — falling back to 5 min"
        effective = 5
    } else if ((60 % interval) != 0) {
        logWarn "Polling interval ${interval} does not divide 60 evenly (cron would be irregular) — falling back to 5 min"
        effective = 5
    }

    Random rng = new Random()
    String cronExpression = "${rng.nextInt(60)} */${effective} * ? * *"
    schedule(cronExpression, "refresh")
    logSched "Polling: every ${effective} min"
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

// Unset counts as on: an install saved before the setting existed keeps encrypting
boolean secretsEncrypted() {
    return settings?.encryptSecrets != false
}

// The description for the driver's encryptSecrets input
String encryptSecretsHelp() {
    return "Encrypted secrets can be read only on this hub. When moving to another hub, leave this on and enter " +
        "them again there: a backup made with it off holds them in plain text. To carry them over instead, turn " +
        "this off and save, back up, restore the backup on the new hub, then turn it back on. With it off, the " +
        "secrets show in this device's preferences and state and in hub backups. Changing this device to " +
        "another driver erases its encrypted secrets."
}

// Moves each secret to where the current mode keeps it. names maps a secret's name to the setting
// the user types it in, or to null for a secret received from a service. Encrypting: a typed or a
// plain stored value goes to state["<name>Enc"] and the plain copy is removed. Not encrypting: the
// stored value is decrypted back into its setting, or into state[name], and the encrypted copy removed;
// one that can't be decrypted stays as it is
void storeSecrets(Map<String, String> names) {
    boolean encrypting = secretsEncrypted()
    names.each { String name, String setting ->
        String encName = "${name}Enc".toString()
        String typed = setting ? device?.getSetting(setting)?.toString() : null
        if (encrypting) {
            String plain = typed ?: (setting ? null : state[name] as String)
            if (plain) writeSecret(name, plain)
            if (typed) device.removeSetting(setting)
            return
        }
        if (state[encName] == null) return
        String plain = typed ?: readSecret(name)
        if (!plain) return
        if (setting) {
            if (!typed) device.updateSetting(setting, [value: plain, type: "password"])
        } else {
            state[name] = plain
        }
        state.remove(encName)
        SECRET_CACHE.remove("${device.id}:${name}".toString())
    }
}

// The secret in clear: a value typed in its setting, else the stored one, else null. A ciphertext that
// can't be decrypted (made on another hub, say) is kept, since the failure may be temporary. The cache holds
// it with a null plaintext, so it counts as not stored until a reboot or a code save, which tries it again.
// A decrypt() that throws is not cached: the next read tries again
String readSecret(String name, String setting = null) {
    String typed = setting ? device?.getSetting(setting)?.toString() : null
    if (typed) return typed
    if (!setting && state[name] != null) return state[name] as String
    String encName = "${name}Enc".toString()
    String enc = state[encName] as String
    if (!enc) return null
    String key = "${device.id}:${name}".toString()
    List<String> hit = SECRET_CACHE.get(key)
    if (hit != null && hit[0] == enc) return hit[1]
    String plain = null
    try {
        plain = decrypt(enc) ?: null    // null for another hub's ciphertext, "" for a value that isn't one
    } catch (Exception e) {
        logWarn "the stored ${name} can't be decrypted now (${e.message}); it is kept"
        return null
    }
    if (!plain) {
        logWarn "the stored ${name} can't be decrypted on this hub (restored from another hub?); enter it or sign in again"
    }
    SECRET_CACHE.put(key, [enc, plain])
    return plain
}

// Whether a secret is typed or stored, without decrypting it. One that failed to decrypt doesn't count.
// Safe in preferences, which the code save evaluates with no device
boolean hasSecret(String name, String setting = null) {
    if (setting && device?.getSetting(setting)) return true
    if (!setting && state[name] != null) return true
    String enc = state["${name}Enc".toString()] as String
    if (!enc) return false
    List<String> hit = SECRET_CACHE.get("${device?.id}:${name}".toString())
    return hit == null || hit[0] != enc || hit[1] != null
}

// Stores a secret received from a service the way the current mode keeps it; null or empty clears it
void writeSecret(String name, String plain) {
    String key = "${device.id}:${name}".toString()
    String encName = "${name}Enc".toString()
    if (!plain) {
        state.remove(name)
        state.remove(encName)
        SECRET_CACHE.remove(key)
        return
    }
    if (secretsEncrypted()) {
        String enc = encrypt(plain)
        state[encName] = enc
        state.remove(name)
        SECRET_CACHE.put(key, [enc, plain])
    } else {
        state[name] = plain
        state.remove(encName)
        SECRET_CACHE.remove(key)
    }
}

// For uninstalled(): drops every cached plaintext of this device
void forgetSecrets() {
    SECRET_CACHE.keySet().removeIf { String k -> k.startsWith("${device.id}:".toString()) }
}
