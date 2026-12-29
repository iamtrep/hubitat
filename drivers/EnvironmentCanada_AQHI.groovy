// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 * Environment Canada AQHI (Air Quality Health Index) Driver for Hubitat
 *
 * Retrieves current AQHI observations, hourly forecasts, and alerts from the
 * Environment Canada GeoMet OGC API (api.weather.gc.ca).
 *
 * Stations without an observation feed (all of Québec since mid-2026) run forecast-only.
 * For observed air quality in Québec, use the Québec Air Quality Index (IQA) driver.
 */

import groovy.transform.CompileStatic
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

@Field static final String CODE_VERSION = "0.5.5"
@Field static final String API_BASE = "https://api.weather.gc.ca/collections"
@Field static final String ALERT_API_BASE = "https://weather.gc.ca/api/app/v3"
@Field static final int HTTP_TIMEOUT = 15
@Field static final int STATION_RETRY_MINUTES = 15
// Polls that get no AQHI value (observation and forecast both failed) log at warn
// until this many in a row, then once at error, then at warn every OUTAGE_REMINDER_MS.
@Field static final int FAILURE_ERROR_THRESHOLD = 3
@Field static final long OUTAGE_REMINDER_MS = 3_600_000L
// Per device and station: the last observation_datetime seen, in epoch ms. In memory: empty after a
// code push or reboot, and the first poll then sends everything. The forecast and alert answers are
// read without a time of their own, so their values go out on change only.
@Field static final ConcurrentHashMap<String, Long> LAST_REPORT = new ConcurrentHashMap<>()

// Station ID → Alert Zone Code mapping (Environment Canada, March 2026)
@Field static final Map<String, String> STATION_TO_ZONE = [
    // Newfoundland & Labrador
    "ABEFS": "NLAQ-001", "AAEOU": "NLAQ-002", "ABYRK": "NLAQ-003", "AADCE": "NLAQ-004", "ABFQA": "NLAQ-005",
    // Prince Edward Island
    "BAEMV": "PEAQ-001", "BADSZ": "PEAQ-002", "BAARG": "PEAQ-003",
    // Nova Scotia
    "CBUCG": "NSAQ-001", "CASWE": "NSAQ-002", "CBLGX": "NSAQ-003", "CBELL": "NSAQ-005",
    "CBDPK": "NSAQ-006", "CAPHL": "NSAQ-007", "CATHI": "NSAQ-008",
    // New Brunswick
    "DAEGW": "NBAQ-001", "DAFMJ": "NBAQ-002", "DADHJ": "NBAQ-003", "DAFQX": "NBAQ-004",
    "DBEDJ": "NBAQ-005", "DALZZ": "NBAQ-006", "DAHEI": "NBAQ-007", "DAEBC": "NBAQ-008",
    // Quebec
    "EHHUN": "QCAQ-001", "EHTWR": "QCAQ-002", "EGLTT": "QCAQ-003",
    // Ontario
    "FEUZB": "ONAQ-001", "FALIF": "ONAQ-002", "FAMXK": "ONAQ-003", "FEAKO": "ONAQ-004",
    "FDGED": "ONAQ-005", "FCGKZ": "ONAQ-006", "FDMOP": "ONAQ-007", "FEVNT": "ONAQ-008",
    "FEVNS": "ONAQ-009", "FDEGT": "ONAQ-010", "FCAEN": "ONAQ-011", "FEVJR": "ONAQ-012",
    "FDGEJ": "ONAQ-013", "FDZCP": "ONAQ-014", "FDJFN": "ONAQ-015", "FAFFD": "ONAQ-016",
    "FAZKI": "ONAQ-017", "FCWYG": "ONAQ-018", "FDQBU": "ONAQ-019", "FDQBX": "ONAQ-020",
    "FCKTB": "ONAQ-021", "FDATE": "ONAQ-022", "FCNJT": "ONAQ-023", "FEUTC": "ONAQ-024",
    "FEARV": "ONAQ-025", "FCIBD": "ONAQ-026", "FAYJG": "ONAQ-027", "FCWOV": "ONAQ-028",
    "FALJI": "ONAQ-029", "FEBWC": "ONAQ-030", "FBKKK": "ONAQ-031", "FBLJL": "ONAQ-032",
    "FBLKS": "ONAQ-033", "FDCHU": "ONAQ-034", "FDSUS": "ONAQ-035", "FCCOT": "ONAQ-036",
    "FCFUU": "ONAQ-040", "FCTOV": "ONAQ-041", "FCWFX": "ONAQ-042", "FEVJS": "ONAQ-043",
    "FDGEM": "ONAQ-044",
    // Manitoba
    "GBEIN": "MBAQ-001", "GADMZ": "MBAQ-002", "GAILW": "MBAQ-003",
    // Saskatchewan
    "HAIMP": "SKAQ-001", "HAHJJ": "SKAQ-002", "HAPNV": "SKAQ-003",
    "HAPKT": "SKAQ-004", "HAUQM": "SKAQ-005", "HASIZ": "SKAQ-006",
    // Alberta
    "IACMP": "ABAQ-001", "IAKID": "ABAQ-002", "IAEJS": "ABAQ-003", "IAFFI": "ABAQ-004",
    "IAFFF": "ABAQ-005", "IADGP": "ABAQ-006", "IAEFD": "ABAQ-007", "IAIUC": "ABAQ-008",
    "IAHMM": "ABAQ-009", "IABOA": "ABAQ-010", "IAFEW": "ABAQ-011", "IAFFM": "ABAQ-012",
    "IAFYX": "ABAQ-013", "IAQFR": "ABAQ-014", "IANHQ": "ABAQ-015", "IAASX": "ABAQ-016",
    "IACGW": "ABAQ-017", "IACIQ": "ABAQ-018", "IAJWU": "ABAQ-019", "IACMW": "ABAQ-020",
    "IAGHN": "ABAQ-021", "IAIDN": "ABAQ-022",
    // British Columbia
    "JBRIK": "BCAQ-001", "JABNO": "BCAQ-002", "JCVCC": "BCAQ-003", "JBXHZ": "BCAQ-004",
    "JAZBU": "BCAQ-005", "JBJFI": "BCAQ-006", "JAFNW": "BCAQ-007", "JAFUV": "BCAQ-008",
    "JBLVS": "BCAQ-009", "JBOBQ": "BCAQ-010", "JAQAL": "BCAQ-011", "JBOAP": "BCAQ-012",
    "JBHJG": "BCAQ-013", "JBNTS": "BCAQ-014", "JCLMX": "BCAQ-015", "JCJHI": "BCAQ-016",
    "JBTMB": "BCAQ-017", "JBBWA": "BCAQ-018", "JCVCJ": "BCAQ-020", "JCAAC": "BCAQ-021",
    "JAHJY": "BCAQ-022", "JAGPB": "BCAQ-023", "JBXCK": "BCAQ-024", "JBMQO": "BCAQ-025",
    "JCMDB": "BCAQ-026", "JAIQY": "BCAQ-027", "JBMPJ": "BCAQ-028",
    // Northwest Territories
    "LBAMG": "NTAQ-001", "LALNA": "NTAQ-002", "LAILN": "NTAQ-003", "LARCU": "NTAQ-004", "LAILM": "NTAQ-005",
    // Nunavut
    "OAUDO": "NUAQ-001", "OATSD": "NUAQ-002", "OATRP": "NUAQ-003",
    // Yukon
    "KAHFT": "YTAQ-001"
]

@Field static final List<String> RISK_COLORS = [
    "#00ccff", // 1 - Low
    "#0099cc", // 2 - Low
    "#006699", // 3 - Low
    "#ffff00", // 4 - Moderate
    "#ffcc00", // 5 - Moderate
    "#ff9933", // 6 - Moderate
    "#ff6666", // 7 - High
    "#ff0000", // 8 - High
    "#cc0000", // 9 - High
    "#990000", // 10 - High
    "#660000"  // 10+ - Very High
]

metadata {
    definition(
        name: "Environment Canada AQHI",
        namespace: "iamtrep",
        author: "pj",
        description: "Air Quality Health Index driver using the Environment Canada GeoMet OGC API — current observations, hourly forecasts, and alerts",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/drivers/EnvironmentCanada_AQHI.groovy"
    ) {
        capability "AirQuality"
        capability "Initialize"
        capability "Refresh"
        capability "Sensor"

        // Current observation
        attribute "aqhi", "number"
        attribute "aqhiRisk", "string"
        attribute "observationTime", "string"

        // Forecast at specific horizons
        attribute "forecast3h", "number"
        attribute "forecast6h", "number"
        attribute "forecast12h", "number"
        attribute "forecast24h", "number"
        attribute "forecastMax", "number"
        attribute "forecastMaxRisk", "string"

        // Trend
        attribute "trend", "enum", ["improving", "stable", "worsening"]

        // Alerts
        attribute "alertCount", "number"
        attribute "alertMessage", "string"

        // Dashboard HTML tile
        attribute "forecastHtml", "string"

        // Meta
        attribute "stationName", "string"
        attribute "dataSource", "enum", ["observation", "forecast"]
        // "current", "unavailable" or the age of the last observation ("8h", "2d 3h"); on change only
        attribute "observationAge", "string"
        attribute "healthStatus", "enum", ["online", "offline"]

        command "findNearestStation"
    }
}

preferences {
    section("Station") {
        input "stationId", "text", title: "Station ID", description: "Leave blank to auto-detect from hub location (e.g. EHHUN for Montréal)", required: false
        input "alertZoneCode", "text", title: "Alert Zone Code", description: "Auto-detected from station; override here if needed (e.g. QCAQ-001)", required: false
        input("pollRate", "number", title: "Polling interval (minutes)\nZero for no polling:", defaultValue: 60, range: "0..1380")
        input("staleThreshold", "number", title: "Observation staleness threshold (hours)\nWarn and fall back to forecast after this many hours without observations:", defaultValue: 6, range: "1..168")
    }
    section("Logging") {
        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
        if (debugEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
        }
    }
}

// Lifecycle

void installed() {
    state.version = CODE_VERSION
    initialize()
}

void uninstalled() {
    unschedule()
    String prefix = "${device.id}:"
    LAST_REPORT.keySet().findAll { String k -> k.startsWith(prefix) }.each { LAST_REPORT.remove(it) }
}

void updated() {
    unschedule()
    initialize()
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
}

void initialize() {
    if (state.version != CODE_VERSION) {
        logVer "New driver version: ${CODE_VERSION} (was: ${state.version})"
        state.version = CODE_VERSION
        // Per-poll scratch now travels in the async callback data
        state.remove("pollErrors")
        state.remove("pollObservationOk")
        // 0.5.4 and earlier stamped the time of each poll in an attribute.
        device.deleteCurrentState("lastUpdated")
    }

    if (debugEnable || traceEnable) {
        runIn(1800, "turnOffDebugLogging")
    }

    String sid = resolveStationId()
    if (!sid) {
        logCfg "No station configured — auto-detecting nearest station from hub location"
        findNearestStation()
        // Also covers a lookup callback that never arrives; a known station makes it a no-op
        runIn(STATION_RETRY_MINUTES * 60, "retryStationLookup", [misfire: "ignore"])
        return
    }

    schedulePoll()
    fetchStationInfo(sid)
}

private String resolveStationId() {
    return stationId ?: state.autoStationId
}

private String resolveAlertZone() {
    if (alertZoneCode) return alertZoneCode
    String sid = resolveStationId()
    if (sid) return STATION_TO_ZONE[sid]
    return null
}

void schedulePoll() {
    int rate = (pollRate != null) ? pollRate as int : 60
    if (rate > 0) {
        Random rng = new Random()
        String cron
        if (rate < 60) {
            cron = "${rng.nextInt(60)} */${rate} * ? * *"
        } else {
            int hours = Math.min(23, Math.max(1, rate.intdiv(60))) // an hour step above 23 makes schedule() throw
            cron = "${rng.nextInt(60)} ${rng.nextInt(60)} */${hours} ? * *"
        }
        schedule(cron, "refresh")
        logSched "Scheduled polling every ${rate} minutes"
    }
}

// Main refresh

void refresh() {
    if (state.version != CODE_VERSION) {
        updated()
        return
    }
    String sid = resolveStationId()
    if (!sid) {
        logWarn "No station configured — use Find Nearest Station or set Station ID in preferences"
        return
    }
    logDebug "Refreshing AQHI data for station ${sid}"
    // Per-poll results ride in each callback's data map, so a poll never sees another's.
    Map poll = [sid: sid, errors: [], observationOk: false]
    if (state.noObservationFeed) {
        state.observationStale = true
        sendChanged(name: "observationAge", value: "unavailable")
        fetchForecast(poll)
        return
    }
    // Chained, not parallel: the forecast's trend and fallback read the observation's result.
    fetchObservation(poll)
}

// ---------- Station info ----------

// Records whether the station publishes observations, then refreshes
void fetchStationInfo(String sid) {
    logNet "Fetching station info for ${sid}"
    Map params = [
        uri: "${API_BASE}/aqhi-stations/items",
        query: [f: "json", location_id: sid],
        contentType: "application/json",
        timeout: HTTP_TIMEOUT
    ]
    asynchttpGet("stationInfoResponse", params, [sid: sid])
}

void stationInfoResponse(resp, Map data) {
    try {
        if (resp.hasError()) {
            logWarn "Error fetching station info: ${resp.getErrorMessage()}"
        } else if (resp.getStatus() != 200) {
            logWarn "Station API returned status ${resp.getStatus()}"
        } else {
            List features = (resp.json as Map)?.features as List
            Map props = features ? ((features[0] as Map)?.properties as Map) : null
            if (props) {
                recordObservationFeed(props)
            } else {
                logWarn "Station ${data.sid} not found in the AQHI station list"
            }
        }
    } catch (Exception e) {
        logWarn "Error parsing station info: ${e.message}"
    }
    refresh()
}

private void recordObservationFeed(Map props) {
    boolean none = !props['url_msc-datamart_observation']
    if (none && !state.noObservationFeed) {
        logCfg "Station ${props.location_id} publishes no observations — using forecasts only"
    }
    state.noObservationFeed = none
}

private void fetchAlertsIfZoned() {
    String zone = resolveAlertZone()
    if (zone) {
        fetchAlerts(zone)
    }
}

// ---------- Observation ----------

void fetchObservation(Map poll) {
    String sid = poll.sid as String
    logNet "Fetching observation for ${sid}"

    // Query goes in the query: map, not inline in the uri: firmware 2.5.1.x drops an
    // inline uri query string. All values here are URL-safe.
    Map params = [
        uri: "${API_BASE}/aqhi-observations-realtime/items",
        query: [f: "json", location_id: sid, latest: "true", limit: 1],
        contentType: "application/json",
        timeout: HTTP_TIMEOUT
    ]

    asynchttpGet("observationResponse", params, poll)
}

void observationResponse(resp, Map data) {
    List errors = ((data?.errors ?: []) as List).collect()
    boolean observationOk = false
    // The value this poll observed goes to the forecast step in the poll data: an event sent here
    // is not always readable from the attribute by the time the forecast's callback runs.
    Map seen = [:]
    try {
        if (resp.hasError()) {
            errors << "observation: ${resp.getErrorMessage()}".toString()
        } else {
            observationOk = parseObservationResponse(resp, errors, seen)
        }
    } catch (Exception e) {
        errors << "observation: ${e.message}".toString()
    }
    fetchForecast([sid: data.sid, errors: errors, observationOk: observationOk, observedAqhi: seen.aqhi?.toString()])
}

// True when the API answered, with or without a new observation. Adds failures to errors.
boolean parseObservationResponse(resp, List errors, Map seen = [:]) {
    if (resp.status != 200) {
        errors << "observation: HTTP ${resp.status}".toString()
        return false
    }

    Map data = resp.json as Map
    List features = data?.features as List
    if (!features || features.isEmpty()) {
        checkObservationStaleness()
        return true
    }

    Map props = (features[0] as Map)?.properties as Map
    if (!props) return true

    BigDecimal aqhi = props.aqhi as BigDecimal
    seen.aqhi = aqhi
    String locationName = props.location_name_en as String
    String obsTime = props.observation_datetime_text_en as String
    String obsDt = props.observation_datetime as String

    int rounded = Math.round(aqhi) as int
    String risk = riskCategory(rounded)

    Long obsMillis = obsDt ? parseISO8601(obsDt) : 0L
    // A newer observation_datetime is a station report: its values go out, changed or not.
    // Otherwise the API repeats the last one and only a changed value goes out.
    boolean fresh = isNewObservation(obsMillis)
    state.lastObservationMillis = obsMillis ?: now()
    if (state.observationStale && state.staleWarned) logInfo "Observations are back (${obsTime})"
    state.observationStale = false
    state.remove("staleWarned")

    boolean changed = sendReading(fresh, [name: "aqhi", value: aqhi, unit: "AQHI"])
    sendReading(fresh, [name: "airQualityIndex", value: aqhiToAQI(rounded)])
    sendReading(fresh, [name: "aqhiRisk", value: risk])
    sendReading(fresh, [name: "observationTime", value: obsTime ?: ""])
    sendChanged(name: "dataSource", value: "observation")
    sendChanged(name: "observationAge", value: "current")
    if (locationName) {
        sendChanged(name: "stationName", value: locationName)
    }

    if (changed) logInfo "AQHI ${aqhi} (${risk}) observed at ${obsTime}"
    else logDebug "AQHI ${aqhi} (${risk}) observed at ${obsTime}${fresh ? '' : ' (repeat)'}"
    return true
}

private void checkObservationStaleness() {
    long lastObs = state.lastObservationMillis != null ? state.lastObservationMillis as long : 0
    if (lastObs == 0) {
        logDebug "No observation available (no previous observation on record)"
        state.observationStale = true
        return
    }

    int thresholdHours = (staleThreshold != null) ? staleThreshold as int : 6
    long ageMillis = now() - lastObs
    long ageHours = ageMillis.intdiv(3600000)

    String ageText
    if (ageHours < 24) {
        ageText = "${ageHours}h"
    } else {
        long days = ageHours.intdiv(24)
        ageText = "${days}d ${ageHours % 24}h"
    }

    // Its text moves by the hour, so this sends at most once an hour while observations are missing.
    sendChanged(name: "observationAge", value: ageText)

    if (ageHours >= thresholdHours) {
        state.observationStale = true
        // Once per stale stretch; parseObservationResponse() logs the return.
        if (!state.staleWarned) {
            logWarn "No observation data for ${ageText} (threshold: ${thresholdHours}h) — using forecast as fallback"
            state.staleWarned = true
        }
    } else {
        state.observationStale = false
        logDebug "No new observation; last observation ${ageText} ago (within threshold)"
    }
}

// ---------- Forecast ----------

void fetchForecast(Map poll) {
    String sid = poll.sid as String
    logNet "Fetching forecast for ${sid}"

    Map params = [
        uri: "${API_BASE}/aqhi-forecasts-realtime/items",
        query: [f: "json", location_id: sid, sortby: "-forecast_datetime", limit: 48],
        contentType: "application/json",
        timeout: HTTP_TIMEOUT
    ]

    asynchttpGet("forecastResponse", params, poll)
}

void forecastResponse(resp, Map data) {
    List errors = ((data?.errors ?: []) as List).collect()
    boolean forecastOk = false
    try {
        if (resp.hasError()) {
            errors << "forecast: ${resp.getErrorMessage()}".toString()
        } else {
            forecastOk = parseForecastResponse(resp, errors, data?.observedAqhi ? new BigDecimal(data.observedAqhi as String) : null)
        }
    } catch (Exception e) {
        errors << "forecast: ${e.message}".toString()
    }
    finishPoll(forecastOk || (data?.observationOk as boolean), errors)
    fetchAlertsIfZoned()
}

// True when the API answered, with or without forecasts. Adds failures to errors.
boolean parseForecastResponse(resp, List errors, BigDecimal observedAqhi = null) {
    if (resp.status != 200) {
        errors << "forecast: HTTP ${resp.status}".toString()
        return false
    }

    Map data = resp.json as Map
    List features = data?.features as List
    if (!features || features.isEmpty()) {
        logDebug "No forecast data available"
        return true
    }

    // Build a sorted list of future forecasts
    long nowMillis = now()
    List<Map> futureForecasts = []
    String locationName = ""

    for (Map f : features) {
        Map props = f?.properties as Map
        if (!props) continue

        String forecastDt = props.forecast_datetime as String
        if (!forecastDt) continue

        long forecastMillis = parseISO8601(forecastDt)
        if (forecastMillis <= nowMillis) continue

        int hoursAhead = (int) (forecastMillis - nowMillis).intdiv(3600000)
        BigDecimal aqhi = props.aqhi as BigDecimal

        futureForecasts << [
            hours: hoursAhead,
            aqhi: aqhi,
            time: props.forecast_datetime_text_en as String ?: "",
            dt: forecastDt
        ]

        if (!locationName) {
            locationName = props.location_name_en as String
        }
    }

    futureForecasts.sort { Map a, Map b -> (a.hours as int) <=> (b.hours as int) }

    if (futureForecasts.isEmpty()) {
        logDebug "No future forecast data"
        return
    }

    // Time-horizon attributes: find closest forecast to each target hour
    Map<Integer, BigDecimal> horizons = [3: null, 6: null, 12: null, 24: null]
    for (Map fc : futureForecasts) {
        int h = fc.hours as int
        for (int target : horizons.keySet()) {
            if (horizons[target] == null && h >= target - 1) {
                horizons[target] = fc.aqhi as BigDecimal
            }
        }
    }

    // The forecast is read without an issue time, so each value goes out on change only.
    if (horizons[3] != null) sendChanged(name: "forecast3h", value: horizons[3], unit: "AQHI")
    if (horizons[6] != null) sendChanged(name: "forecast6h", value: horizons[6], unit: "AQHI")
    if (horizons[12] != null) sendChanged(name: "forecast12h", value: horizons[12], unit: "AQHI")
    if (horizons[24] != null) sendChanged(name: "forecast24h", value: horizons[24], unit: "AQHI")

    // Forecast max
    BigDecimal maxAqhi = 0
    String maxTime = ""
    for (Map fc : futureForecasts) {
        BigDecimal val = fc.aqhi as BigDecimal
        if (val > maxAqhi) {
            maxAqhi = val
            maxTime = fc.time as String
        }
    }

    if (maxAqhi > 0) {
        int rounded = Math.round(maxAqhi) as int
        sendChanged(name: "forecastMax", value: maxAqhi, unit: "AQHI")
        sendChanged(name: "forecastMaxRisk", value: riskCategory(rounded))
        logDebug "Forecast max AQHI: ${maxAqhi} (${riskCategory(rounded)})"
    }

    // Trend: compare current AQHI to average of next 3 hours
    BigDecimal currentAqhi = observedAqhi != null ? observedAqhi : device.currentValue("aqhi") as BigDecimal
    if (currentAqhi != null && futureForecasts.size() >= 3) {
        BigDecimal sum = 0
        int count = 0
        for (Map fc : futureForecasts) {
            if (count >= 3) break
            sum += fc.aqhi as BigDecimal
            count++
        }
        BigDecimal avg = sum / count
        BigDecimal diff = avg - currentAqhi
        String trend
        if (diff > 0.5) {
            trend = "worsening"
        } else if (diff < -0.5) {
            trend = "improving"
        } else {
            trend = "stable"
        }
        sendChanged(name: "trend", value: trend)
    }

    // HTML tile
    buildForecastHtml(futureForecasts)

    // Fall back to forecast when observation is missing or stale
    boolean useForecastFallback = (currentAqhi == null) || state.observationStale
    if (useForecastFallback && !futureForecasts.isEmpty()) {
        BigDecimal aqhi = futureForecasts[0].aqhi as BigDecimal
        int rounded = Math.round(aqhi) as int
        boolean changed = sendChanged(name: "aqhi", value: aqhi, unit: "AQHI")
        sendChanged(name: "airQualityIndex", value: aqhiToAQI(rounded))
        sendChanged(name: "aqhiRisk", value: riskCategory(rounded))
        changed = sendChanged(name: "dataSource", value: "forecast") || changed
        if (locationName) {
            sendChanged(name: "stationName", value: locationName)
        }
        String line = "AQHI ${aqhi} (${riskCategory(rounded)}) from forecast${state.noObservationFeed ? '' : ' fallback — observations unavailable'}"
        if (changed) logInfo line
        else logDebug line
    }
    return true
}

// --- Outage handling ---

// A poll fails when neither the observation nor the forecast came back. One that
// got either is a success; the other's failure is logged at warn.
private void finishPoll(boolean gotData, List errors) {
    String errs = errors.join("; ")
    if (gotData) {
        pollSucceeded()
        if (errs) logWarn "partial refresh: ${errs}"
    } else {
        pollFailed(errs ?: "no AQHI data")
    }
}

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
        logError "AQHI service unreachable since ${formatClock(since)}: ${msg}"
        state.lastOutageReminder = t
        updateHealth("offline", "AQHI service unreachable")
    } else if (t - ((state.lastOutageReminder ?: 0L) as long) >= OUTAGE_REMINDER_MS) {
        logWarn "AQHI service still unreachable after ${formatDuration(t - since)} (${n} polls failed): ${msg}"
        state.lastOutageReminder = t
    } else {
        logDebug "poll failed (${n}): ${msg}"
    }
}

private void pollSucceeded() {
    int n = (state.pollFailures ?: 0) as int
    String recovery = null
    if (n >= FAILURE_ERROR_THRESHOLD) {
        recovery = "AQHI service back after ${formatDuration(now() - (state.pollFailingSince as long))} (${n} polls failed)"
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

// True when obsMillis is newer than the last observation time seen for this device and station,
// and records it. A missing time counts as a repeat.
private boolean isNewObservation(Long obsMillis) {
    if (!obsMillis) return false
    String key = "${device.id}:${resolveStationId()}".toString()
    Long last = LAST_REPORT.get(key)
    if (last != null && obsMillis <= last) return false
    LAST_REPORT.put(key, obsMillis)
    return true
}

// A station report goes out with plain sendEvent; a repeat through sendChanged.
// Returns true when the value differs from the current one.
private boolean sendReading(boolean fresh, Map evt) {
    if (!fresh) return sendChanged(evt)
    boolean changed = device.currentState(evt.name as String)?.value != evt.value.toString()
    sendEvent(evt)
    return changed
}

private String formatClock(long t) {
    return new Date(t).format("yyyy-MM-dd HH:mm", location.timeZone)
}

private static String formatDuration(long ms) {
    long minutes = ms.intdiv(60000L)
    if (minutes < 60) return "${minutes} min"
    return "${minutes.intdiv(60L)} h ${minutes % 60} min"
}

void buildForecastHtml(List<Map> forecasts) {
    // Show up to 24 hours, one bar per hour
    int maxHours = Math.min(forecasts.size(), 24) as int

    StringBuilder sb = new StringBuilder()
    sb.append('<style>')
    sb.append('.aqf{font-family:sans-serif;font-size:11px}')
    sb.append('.aqf td{padding:1px 3px;text-align:center}')
    sb.append('.bar{display:inline-block;width:14px;border-radius:2px}')
    sb.append('</style>')
    sb.append('<table class="aqf"><tr>')

    // Bar row
    for (int i = 0; i < maxHours; i++) {
        int val = Math.round(forecasts[i].aqhi as BigDecimal) as int
        int barHeight = Math.max(8, val * 6) as int
        String color = riskColor(val)
        sb.append("<td><div class=\"bar\" style=\"height:${barHeight}px;background:${color}\"></div></td>")
    }
    sb.append('</tr><tr>')

    // Value row
    for (int i = 0; i < maxHours; i++) {
        int val = Math.round(forecasts[i].aqhi as BigDecimal) as int
        sb.append("<td>${val}</td>")
    }
    sb.append('</tr><tr>')

    // Hour labels (every 3rd)
    for (int i = 0; i < maxHours; i++) {
        int h = forecasts[i].hours as int
        if (i % 3 == 0) {
            sb.append("<td style=\"color:#888\">${h}h</td>")
        } else {
            sb.append('<td></td>')
        }
    }
    sb.append('</tr></table>')

    sendChanged(name: "forecastHtml", value: sb.toString())
}

// ---------- Alerts ----------

void fetchAlerts(String zoneCode) {
    String url = "${ALERT_API_BASE}/en/AQHIAlert/${zoneCode}"
    logNet "Fetching alerts: ${url}"

    Map params = [
        uri: url,
        contentType: "application/json",
        timeout: HTTP_TIMEOUT
    ]

    asynchttpGet("alertResponse", params)
}

void alertResponse(resp, Map data) {
    try {
        if (resp.hasError()) {
            logWarn "Error fetching alerts: ${resp.getErrorMessage()}"
        } else {
            parseAlertResponse(resp)
        }
    } catch (Exception e) {
        logWarn "Error fetching alerts: ${e.message}"
    }
}

void parseAlertResponse(resp) {
    if (resp.status != 200) {
        logWarn "Alert API returned status ${resp.status}"
        return
    }

    Map data = resp.json as Map
    List alerts = data?.alerts as List ?: []
    int count = alerts.size()

    // The alert answer is read without a time of its own: values go out on change only.
    sendChanged(name: "alertCount", value: count)

    if (count > 0) {
        // Concatenate alert descriptions
        List<String> messages = []
        for (Map alert : alerts) {
            String desc = alert?.description as String ?: alert?.title as String ?: "AQHI Alert"
            messages << desc
        }
        String msg = messages.join("; ")
        if (sendChanged(name: "alertMessage", value: msg)) logInfo "AQHI alert(s): ${msg}"
        else logDebug "AQHI alert(s) unchanged: ${msg}"
    } else {
        sendChanged(name: "alertMessage", value: "none")
    }
}

// ---------- Find nearest station ----------

void findNearestStation() {
    BigDecimal hubLat = location.latitude as BigDecimal
    BigDecimal hubLon = location.longitude as BigDecimal

    if (!hubLat || !hubLon) {
        logWarn "Hub location not configured — set latitude/longitude in hub settings first"
        return
    }

    logInfo "Finding nearest AQHI station to hub location (${hubLat}, ${hubLon})..."

    Map params = [
        uri: "${API_BASE}/aqhi-stations/items",
        query: [f: "json", limit: 200],
        contentType: "application/json",
        timeout: HTTP_TIMEOUT
    ]

    // Async: initialize() calls this on hub start and save, which must not block.
    asynchttpGet("stationsResponse", params, [lat: hubLat.toString(), lon: hubLon.toString()])
}

void stationsResponse(resp, Map data) {
    if (resp.hasError()) {
        logWarn "Error fetching stations: ${resp.getErrorMessage()}"
        scheduleStationRetry()
        return
    }
    if (resp.getStatus() != 200) {
        logWarn "Stations API returned status ${resp.getStatus()}"
        scheduleStationRetry()
        return
    }
    try {
        parseStationsResponse(resp.json as Map, new BigDecimal(data.lat as String), new BigDecimal(data.lon as String))
    } catch (Exception e) {
        logWarn "Error parsing stations: ${e.message}"
        scheduleStationRetry()
    }
}

private void parseStationsResponse(Map data, BigDecimal hubLat, BigDecimal hubLon) {
    List features = data?.features as List
    if (!features || features.isEmpty()) {
        logWarn "No AQHI stations found"
        scheduleStationRetry()
        return
    }

    String nearestId = ""
    String nearestName = ""
    Map nearestProps = null
    double nearestDist = Double.MAX_VALUE

    for (Map feature : features) {
        Map props = feature?.properties as Map
        Map geometry = feature?.geometry as Map
        if (!props || !geometry) continue

        List coords = geometry.coordinates as List
        if (!coords || coords.size() < 2) continue

        double sLon = coords[0] as double
        double sLat = coords[1] as double
        double dist = haversine(hubLat as double, hubLon as double, sLat, sLon)

        if (dist < nearestDist) {
            nearestDist = dist
            nearestId = props.location_id as String
            nearestName = props.location_name_en as String
            nearestProps = props
        }
    }

    if (nearestId) {
        state.autoStationId = nearestId
        state.autoStationName = nearestName
        state.autoStationDistance = Math.round(nearestDist) as int
        recordObservationFeed(nearestProps)
        logInfo "Nearest station: ${nearestName} (${nearestId}), ${Math.round(nearestDist)} km away"
        sendEvent(name: "stationName", value: nearestName)

        schedulePoll()
        runIn(2, "refresh")
    } else {
        logWarn "Could not determine nearest station"
        scheduleStationRetry()
    }
}

// The lookup failed: nothing is polled until a station is known, so try again later
private void scheduleStationRetry() {
    logWarn "Station lookup failed; trying again in ${STATION_RETRY_MINUTES} minutes"
    runIn(STATION_RETRY_MINUTES * 60, "retryStationLookup", [misfire: "ignore"])
}

void retryStationLookup() {
    if (!resolveStationId()) findNearestStation()
}

@CompileStatic
static double haversine(double lat1, double lon1, double lat2, double lon2) {
    double R = 6371.0
    double dLat = Math.toRadians(lat2 - lat1)
    double dLon = Math.toRadians(lon2 - lon1)
    double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
               Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
               Math.sin(dLon / 2) * Math.sin(dLon / 2)
    double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    return R * c
}

// ---------- Helpers ----------

@CompileStatic
static String riskCategory(int value) {
    if (value <= 0) return "Unknown"
    if (value <= 3) return "Low Risk"
    if (value <= 6) return "Moderate Risk"
    if (value <= 10) return "High Risk"
    return "Very High Risk"
}

@CompileStatic
static String riskColor(int value) {
    if (value <= 0) return "#cccccc"
    int idx = Math.min(value, 11) - 1
    return RISK_COLORS[idx]
}

@CompileStatic
static int aqhiToAQI(int aqhi) {
    if (aqhi <= 0) return 0
    if (aqhi <= 3) return aqhi * 17
    if (aqhi <= 6) return 51 + (aqhi - 3) * 33
    if (aqhi <= 10) return 151 + (aqhi - 7) * 37
    return 301
}

long parseISO8601(String dt) {
    try {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'")
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"))
        return sdf.parse(dt).getTime()
    } catch (Exception e) {
        return 0
    }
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

void turnOffDebugLogging() {
    logWarn "Debug logging disabled"
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
}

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
