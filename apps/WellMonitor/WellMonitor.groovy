// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 Well Monitor

 Monitors a residential well: pump cycles (via power metering on the pump switch),
 downstream water flow events (via a flow-rate meter), tank usage between cycles,
 daily/hourly consumption patterns, and emergency shutoff. CSV-logged history with
 a self-hosted SPA dashboard served via OAuth.
 */
import groovy.transform.CompileStatic
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap
import groovy.json.JsonOutput
import com.hubitat.app.DeviceWrapper
import com.hubitat.hub.domain.Event
import com.hubitat.hub.domain.Hub
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

@Field static final String APP_NAME = "Well Monitor"
@Field static final String CODE_VERSION = "0.11.9"
@Field static final int SHUTOFF_MAX_ATTEMPTS = 10
// After SHUTOFF_MAX_ATTEMPTS one-minute resends, off goes out once per this many watchdog minutes.
@Field static final int SHUTOFF_SLOW_RESEND_MINUTES = 10
@Field static final String DASHBOARD_FILE = "wellmonitor-dashboard.html"
@Field static final String CHARTJS_FILE = "wellpump-chart.min.js"

@Field static final String IMPORT_URL_APP = "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/WellMonitor/WellMonitor.groovy"
@Field static final String IMPORT_URL_WEB = "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/WellMonitor/wellmonitor-dashboard.html"

// App id -> start time of an in-flight UI download. Keyed by instance because @Field static
// is shared by every WellMonitor instance; an entry older than UI_SYNC_TIMEOUT_MS counts as
// a lost callback.
@Field static final ConcurrentHashMap<String, Long> uiSyncPending = new ConcurrentHashMap<>()
@Field static final long UI_SYNC_TIMEOUT_MS = 45000L
// Least time between the downloads the /dashboard endpoint starts on its own.
@Field static final long UI_AUTO_SYNC_INTERVAL_MS = 300000L

definition(
    name: APP_NAME,
    namespace: "iamtrep",
    author: "pj",
    description: "Monitors well pump cycles, downstream consumption, tank usage, and emergency shutoff",
    menu: "Automations", // new in platform 2.5.0
    category: "Utility",
    iconUrl: "",
    iconX2Url: "",
    importUrl: IMPORT_URL_APP,
    documentationLink: "https://github.com/iamtrep/hubitat/tree/main/apps/WellMonitor",
    oauth: true,
    singleThreaded: true
)

mappings {
    path('/dashboard')   { action: [GET: 'getDashboardHtml'] }
    path('/chart.js')    { action: [GET: 'getChartJs'] }
    path('/api/status')  { action: [GET: 'getStatusJson'] }
    path('/api/cycles')  { action: [GET: 'getCyclesJson'] }
    path('/api/flow')    { action: [GET: 'getFlowJson'] }
    path('/api/stats')   { action: [GET: 'getStatsJson'] }
    path('/api/version') { action: [GET: 'getVersionJson'] }
    path('/api/ui/sync') { action: [POST: 'apiSyncUI'] }
    path('/csv/cycles')  { action: [GET: 'getCyclesCsv'] }
    path('/csv/flow')    { action: [GET: 'getFlowCsv'] }
}

preferences {
    page(name: "mainPage")
    page(name: "historyPage")
    page(name: "flowHistoryPage")
}

// ==================== Preferences Pages ====================

Map mainPage() {
    dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
        section("Current Status") {
            paragraph getStatusText()
        }

        section("Dashboard") {
            if (state.accessToken) {
                String dashboardUrl = "${getFullLocalApiServerUrl()}/dashboard?access_token=${state.accessToken}"
                paragraph "<a href='${dashboardUrl}' target='_blank' rel='noopener' style='font-size:1.1em;font-weight:500'>Open Dashboard &#8599;</a><br><small style='color:var(--text-color-secondary)'>Charts, statistics, and full history</small>"
            } else {
                paragraph "<i>Dashboard not available. Enable OAuth in the app code editor and click Done to reinitialize.</i>"
            }
        }

        section("App Name", hideable: true, hidden: true) {
            label title: "Set App Label", required: false
        }

        section("Devices", hideable: true, hidden: false) {
            input "pumpSwitch", "capability.powerMeter",
                title: "Pump Switch (with power metering)",
                required: true, submitOnChange: true
            if (pumpSwitch && !pumpSwitch.hasCommand("off")) {
                paragraph "<b style='color:var(--hubitat-validation-color, #d32f2f)'>${esc(pumpSwitch.displayName)} has no off command: the emergency shutoff cannot turn it off. Select a switch with power metering.</b>"
            }
            input "waterMeter", "capability.liquidFlowRate",
                title: "Water Meter Device",
                description: "Device with a volume attribute (e.g., Sinope VA4220ZB)",
                required: true, submitOnChange: true
            if (waterMeter) {
                input "waterMeterAttribute", "enum",
                    title: "Volume attribute",
                    options: getDeviceAttributes(waterMeter),
                    defaultValue: "volume", required: true
            }
            input "pumpActiveSwitch", "capability.switch",
                title: "Virtual Pump Active Switch (optional)",
                description: "Turned ON/OFF to reflect pump state",
                required: false
            input "emergencyLeakSensor", "capability.waterSensor",
                title: "Emergency Leak Sensor (optional)",
                description: "Virtual water sensor activated on emergency shutoff",
                required: false
            input "flowIndicatorSwitch", "capability.switch",
                title: "Virtual Water Flow Indicator (optional)",
                description: "Turned ON/OFF to reflect water flow state",
                required: false
            input "notificationDevices", "capability.notification",
                title: "Notification Devices (optional)",
                required: false, multiple: true
        }

        section("Power Thresholds", hideable: true, hidden: true) {
            input "powerOnThreshold", "number",
                title: "Power ON threshold (watts)",
                description: "Power above this means pump is running",
                defaultValue: 100, required: true
            input "powerOffThreshold", "number",
                title: "Power OFF threshold (watts)",
                description: "Power below this means pump is off",
                defaultValue: 10, required: true
            if (powerOffThreshold != null && powerOnThreshold != null &&
                    (powerOffThreshold as int) >= (powerOnThreshold as int)) {
                paragraph "<span style='color:var(--hubitat-validation-color, #d32f2f)'>Warning: OFF threshold must be less than ON threshold for reliable detection.</span>"
            }
        }

        section("Emergency Shutoff", hideable: true, hidden: true) {
            input "enableEmergencyShutoff", "bool",
                title: "Enable emergency shutoff",
                description: "Automatically turn off pump if it runs too long",
                defaultValue: true, required: false
            input "emergencyTimeoutSeconds", "number",
                title: "Emergency shutoff timeout (seconds)",
                defaultValue: 300, required: true, range: "10..3600"
        }

        section("Water Flow Tracking", hideable: true, hidden: true) {
            input "enableFlowTracking", "bool",
                title: "Enable water flow tracking",
                description: "Track individual water flow events via the water meter's rate attribute",
                defaultValue: true, required: false
            input "flowCsvFileName", "text",
                title: "Flow CSV file name",
                defaultValue: "waterFlow.csv", required: true
        }

        section("CSV Logging", hideable: true, hidden: true) {
            input "enableCsvLogging", "bool",
                title: "Enable CSV file logging",
                defaultValue: true, required: false
            input "csvFileName", "text",
                title: "CSV file name",
                defaultValue: "pumpCycles.csv", required: true
        }

        section("Logging", hideable: true, hidden: true) {
            input name: "txtEnable", type: "bool",
                title: "Enable info logging",
                defaultValue: true
            input name: "debugEnable", type: "bool",
                title: "Enable debug logging",
                description: "Auto-disables after 30 minutes.",
                defaultValue: false, submitOnChange: true
            if (debugEnable) {
                input name: "traceEnable", type: "bool",
                    title: "Enable trace logging",
                    description: "Very chatty; auto-disables with debug.",
                    defaultValue: false
            }
        }

        section("Pump Cycle History", hideable: true, hidden: false) {
            List<Map> cycleHistory = state.cycleHistory
            if (cycleHistory) {
                String td = "style='border:1px solid var(--surface-border);padding:4px 8px'"
                String tdR = "style='border:1px solid var(--surface-border);padding:4px 8px;text-align:right'"
                String table = "<table style='border-collapse:collapse;width:100%'>" +
                    "<thead><tr style='background:var(--surface-200)'>" +
                    "<th ${td}>Date/Time</th><th ${tdR}>Duration</th>" +
                    "<th ${tdR}>Coincident Flow</th><th ${tdR}>Coincident Rate</th><th ${tdR}>Tank Usage</th>" +
                    "</tr></thead><tbody>"
                int count = Math.min(cycleHistory.size(), 10)
                for (int i = 0; i < count; i++) {
                    Map entry = cycleHistory[i] as Map
                    String tankUsage = deriveTankUsage(entry, i + 1 < cycleHistory.size() ? cycleHistory[i + 1] as Map : null)
                    table += "<tr>" +
                        "<td ${td}>${entry.date}</td>" +
                        "<td ${tdR}>${fmtDec(entry.durationS)}s</td>" +
                        "<td ${tdR}>${fmtVol(entry.coincidentFlowL)}L</td>" +
                        "<td ${tdR}>${fmtDec(entry.coincidentLpm)} LPM</td>" +
                        "<td ${tdR}>${tankUsage}</td>" +
                        "</tr>"
                }
                table += "</tbody></table>"
                paragraph table
            } else {
                paragraph "No pump cycles recorded yet."
            }
            href "historyPage", title: "View full history & statistics", description: "All recorded pump cycles with min/max stats"
        }

        section("Water Flow History", hideable: true, hidden: false) {
            List<Map> flowHistory = state.flowHistory
            if (flowHistory) {
                String td = "style='border:1px solid var(--surface-border);padding:4px 8px'"
                String tdR = "style='border:1px solid var(--surface-border);padding:4px 8px;text-align:right'"
                String table = "<table style='border-collapse:collapse;width:100%'>" +
                    "<thead><tr style='background:var(--surface-200)'>" +
                    "<th ${td}>Date/Time</th><th ${tdR}>Duration</th>" +
                    "<th ${tdR}>Volume</th>" +
                    "</tr></thead><tbody>"
                int count = Math.min(flowHistory.size(), 10)
                for (int i = 0; i < count; i++) {
                    Map entry = flowHistory[i] as Map
                    table += "<tr>" +
                        "<td ${td}>${entry.date}</td>" +
                        "<td ${tdR}>${fmtDec(entry.durationS)}s</td>" +
                        "<td ${tdR}>${fmtVol(entry.volumeL)}L</td>" +
                        "</tr>"
                }
                table += "</tbody></table>"
                paragraph table
            } else {
                paragraph "No water flow events recorded yet."
            }
            href "flowHistoryPage", title: "View full flow history", description: "All recorded water flow events"
        }

        section("") {
            paragraph "<small>${APP_NAME} v${CODE_VERSION}</small>"
        }
    }
}

Map historyPage() {
    dynamicPage(name: "historyPage", title: "Pump Cycle History") {
        List<Map> cycleHistory = state.cycleHistory
        if (!cycleHistory) {
            section { paragraph "No pump cycles recorded yet." }
            return
        }

        section("Statistics") {
            StringBuilder stats = new StringBuilder()

            // All-time stats from running counters
            Map allTime = computeAllTimeStats()
            if (allTime) {
                stats.append("Total cycles: <b>${allTime.totalCycles}</b>")
                if (allTime.cyclesPerDay) {
                    stats.append(" (${fmtDec(allTime.cyclesPerDay)}/day)")
                }
                stats.append("<br/>")
                if (allTime.totalFlowVolumeL && (allTime.totalFlowVolumeL as BigDecimal) > 0) {
                    stats.append("Total consumption (flow events): <b>${fmtVol(allTime.totalFlowVolumeL)}L</b><br/>")
                }
                if (allTime.totalTankUsageL && (allTime.totalTankUsageL as BigDecimal) > 0) {
                    stats.append("Total tank usage (between cycles): <b>${fmtVol(allTime.totalTankUsageL)}L</b><br/>")
                }
                stats.append("Duration: mean <b>${fmtDec(allTime.meanDurationS)}s</b> \u00b1 ${fmtDec(allTime.stddevDurationS)}s<br/>")
                stats.append("Coincident flow / cycle: mean <b>${fmtVol(allTime.meanCoincidentFlowL)}L</b> \u00b1 ${fmtVol(allTime.stddevCoincidentFlowL)}L<br/>")
                if (allTime.longestRunS) {
                    stats.append("Longest: <b>${fmtDec(allTime.longestRunS)}s</b> (${allTime.longestRunDate})<br/>")
                }
                if (allTime.shortestRunS) {
                    stats.append("Shortest: <b>${fmtDec(allTime.shortestRunS)}s</b> (${allTime.shortestRunDate})<br/>")
                }
            }

            // Recent window stats (median, etc.)
            Map recent = computeCycleStats()
            if (recent) {
                stats.append("<br/><b>Recent ${recent.recentCount} cycles:</b><br/>")
                stats.append("Duration: median <b>${fmtDec(recent.medianDurationS)}s</b>, mean ${fmtDec(recent.meanDurationS)}s \u00b1 ${fmtDec(recent.stddevDurationS)}s<br/>")
                stats.append("Coincident flow: median <b>${fmtVol(recent.medianCoincidentFlowL)}L</b>, mean ${fmtVol(recent.meanCoincidentFlowL)}L \u00b1 ${fmtVol(recent.stddevCoincidentFlowL)}L<br/>")
            }

            if (allTime.firstCycleDate) {
                stats.append("<br/><small>First recorded cycle: ${allTime.firstCycleDate}</small>")
            }

            paragraph stats.toString()
        }

        section("") {
            paragraph "View the <b>Dashboard</b> for full history, charts, and detailed analysis."
        }
    }
}

Map flowHistoryPage() {
    dynamicPage(name: "flowHistoryPage", title: "Water Flow History") {
        List<Map> flowHistory = state.flowHistory
        if (!flowHistory) {
            section { paragraph "No water flow events recorded yet." }
            return
        }

        section("Statistics") {
            StringBuilder stats = new StringBuilder()
            stats.append("Total flow events: <b>${(state.totalFlowEventCount ?: flowHistory.size())}</b><br/>")
            if (state.totalFlowVolume) {
                stats.append("Total volume: <b>${fmtVol(state.totalFlowVolume)}L</b><br/>")
            }
            paragraph stats.toString()
        }

        section("") {
            paragraph "View the <b>Dashboard</b> for full flow history and charts."
        }
    }
}

// ==================== Lifecycle ====================

void installed() {
    logDebug("Installed with settings: ${settings}")
    runIn(1, 'syncUIForced')
    initialize()
}

void updated() {
    logDebug("Updated with settings: ${settings}")
    unsubscribe()
    unschedule()
    runIn(1, 'syncUIForced')
    initialize()
}

void initialize() {
    logDebug("Initializing...")
    checkVersion(false)
    if (pumpSwitch && !pumpSwitch.hasCommand("off")) {
        logError("${pumpSwitch.displayName} has no off command: the emergency shutoff cannot turn it off. Select a switch with power metering.")
    }

    // Initialize state variables if not set
    if (state.previousPower == null) state.previousPower = 0
    if (state.pumpBegin == null) state.pumpBegin = 0
    if (state.pumpRunning == null) state.pumpRunning = false
    if (state.pumpCurrentDuration == null) state.pumpCurrentDuration = 0
    if (state.lastRunDuration == null) state.lastRunDuration = 0
    // lastRunCoincidentFlow / lastRunCoincidentLpm intentionally left unset until first cycle;
    // reads use `?: 0`, and defaulting here would pre-empt the v3 migration's rename copy.
    if (state.pumpTimeMax == null) state.pumpTimeMax = 0
    if (state.pumpTimeMaxDate == null) state.pumpTimeMaxDate = ""
    if (state.pumpTimeMin == null) state.pumpTimeMin = 0
    if (state.pumpTimeMinDate == null) state.pumpTimeMinDate = ""
    if (state.totalTankUsage == null) state.totalTankUsage = 0.0
    // state.lastCycleVolumeAtEnd: raw meter reading at end of previous cycle (null until first cycle completes)
    if (state.cycleHistory == null) state.cycleHistory = []

    // Running counters for aggregate statistics
    // totalCoincidentFlow / totalCoincidentFlowSq intentionally left unset — see note above.
    if (state.totalCycleCount == null) state.totalCycleCount = 0
    if (state.totalPumpDurationS == null) state.totalPumpDurationS = 0.0
    if (state.totalPumpDurationSqS == null) state.totalPumpDurationSqS = 0.0
    if (state.firstCycleDate == null) state.firstCycleDate = ""
    if (state.firstCycleTimestamp == null) state.firstCycleTimestamp = 0

    // Flow tracking state
    if (state.flowActive == null) state.flowActive = false
    if (state.flowBeginTime == null) state.flowBeginTime = 0
    if (state.lastFlowDuration == null) state.lastFlowDuration = 0.0
    if (state.lastFlowVolume == null) state.lastFlowVolume = 0.0
    if (state.flowHistory == null) state.flowHistory = []
    if (state.totalFlowVolume == null) state.totalFlowVolume = 0.0
    if (state.totalFlowEventCount == null) state.totalFlowEventCount = 0

    // Create access token for dashboard API endpoints
    if (!state.accessToken) {
        try {
            createAccessToken()
            logCfg("Access token created for dashboard API")
        } catch (Exception e) {
            logError("Failed to create access token: ${e.message}. Enable OAuth in the app code editor.")
        }
    }

    // One-time migration of running counters from existing history
    migrateRunningCounters()

    // Subscribe to power events from pump switch
    subscribe(pumpSwitch, "power", powerHandler)

    // Subscribe to water meter events
    if (waterMeter) {
        subscribe(waterMeter, waterMeterAttribute ?: "volume", volumeHandler)
        if (enableFlowTracking != false) {
            subscribe(waterMeter, "rate", rateHandler)
        }
    }

    // Hub-restart recovery — initialize() is not called on reboot.
    subscribe(location, "systemStart", systemStartHandler)

    // Auto-disable debug/trace after 30 minutes so verbose logging doesn't get left on indefinitely.
    if (debugEnable || traceEnable) runIn(1800, "logsOff")

    // Daily off-peak UI sync so a manually-uploaded HTML drifts back into alignment with the
    // groovy version if the user upgrades the app code via GitHub import.
    schedule("0 17 3 * * ?", "scheduledUISync")

    recoverPumpState()
    recoverFlowState()

    logCfg("${APP_NAME} initialized. Pump running: ${state.pumpRunning}")
}

void checkVersion(boolean reinit = true) {
    if (state.version == CODE_VERSION) return
    if (!reinit) {
        logVer "New version: ${CODE_VERSION} (was: ${state.version})"
        state.version = CODE_VERSION
        state.remove("reinitArmedAt")
        return
    }
    if (now() - ((state.reinitArmedAt ?: 0L) as long) < 60000L) return
    state.reinitArmedAt = now()
    runIn(1, "updated", [misfire: "ignore"])
}

void systemStartHandler(evt) {
    checkVersion()
    logInfo("Hub started — re-evaluating pump state")
    recoverPumpState()
    recoverFlowState()
}

private BigDecimal currentPumpPower() {
    Object raw = pumpSwitch?.currentValue("power")
    if (raw == null) return null
    try {
        return raw as BigDecimal
    } catch (Exception e) {
        return null
    }
}

// Re-derives the pump's state from its current power. Runs on Done, on a code push and on hub
// start: the first two arrive after unschedule() has removed the emergency timers, and a start or
// a stop may have happened while the hub was down.
private void recoverPumpState() {
    if (state.shutoffPending) {
        runEvery1Minute("pumpWatchdog")
        return
    }

    BigDecimal currentPower = currentPumpPower()
    int onThreshold = (powerOnThreshold ?: 100) as int
    int offThreshold = (powerOffThreshold ?: 10) as int

    if (!state.pumpRunning) {
        if (currentPower != null && currentPower > onThreshold) {
            logWarn("Pump draws ${currentPower}W but its start was not seen. Monitoring from now.")
            handlePumpStarted(now())
        }
        return
    }

    // Same rule as powerHandler: a started pump runs until it reads below the off threshold.
    if (currentPower != null && currentPower < offThreshold) {
        logWarn("Pump was running before restart but is now off (${currentPower}W). Cycle data lost.")
        state.pumpRunning = false
        if (pumpActiveSwitch) pumpActiveSwitch.off()
        return
    }

    if (currentPower == null) logWarn("Recovery: pump power unavailable, keeping the emergency timer")
    armEmergencyTimers()
}

// Schedules the emergency shutoff for what is left of the time limit, counted from state.pumpBegin.
private void armEmergencyTimers() {
    if (enableEmergencyShutoff == false) return
    long elapsed = now() - (state.pumpBegin as long)
    long remaining = ((emergencyTimeoutSeconds ?: 300) as int) * 1000L - elapsed
    if (remaining > 0) {
        int remainingSeconds = Math.max(1, Math.round(remaining / 1000.0) as int)
        runIn(remainingSeconds, "emergencyShutoff")
        runEvery1Minute("pumpWatchdog")
        logInfo("Recovered running pump state, emergency timer rescheduled (${remainingSeconds}s remaining)")
    } else {
        logWarn("Recovered running pump state but emergency timeout already exceeded - triggering shutoff")
        emergencyShutoff()
    }
}

// A flow that ended while nobody watched (hub down, flow tracking off) leaves flowActive set. The
// next flow would then be merged with it, so the flag is cleared and no event is recorded.
private void recoverFlowState() {
    if (!state.flowActive) return
    if (waterMeter && enableFlowTracking != false) {
        Object rawRate = waterMeter.currentValue("rate")
        if (rawRate == null) return
        try {
            if ((rawRate as BigDecimal) > 0) return
        } catch (Exception e) {
            return
        }
    }
    logWarn("Water flow ended while it was not watched. The event is not recorded.")
    state.flowActive = false
    if (flowIndicatorSwitch) flowIndicatorSwitch.off()
}

// ==================== Event Handler ====================

void powerHandler(Event evt) {
    checkVersion()
    BigDecimal currentPower = 0
    try {
        currentPower = evt.value as BigDecimal
    } catch (Exception e) {
        logWarn("Could not parse power value '${evt.value}': ${e.message}")
        return
    }

    // Event time, not now(): a handler queued behind another (singleThreaded) would
    // otherwise shift pump start/stop times by the wait.
    long currentTime = eventTimeMs(evt)
    BigDecimal prevPower = (state.previousPower ?: 0) as BigDecimal
    int offThreshold = (powerOffThreshold ?: 10) as int
    int onThreshold = (powerOnThreshold ?: 100) as int

    logEvt("Power event: ${currentPower}W (previous: ${prevPower}W)")

    // After an emergency shutoff the pump is not a new cycle until it has been seen off.
    if (state.shutoffPending) {
        if (currentPower < offThreshold) confirmShutoff(currentPower)
        state.previousPower = currentPower
        return
    }

    // Hysteresis on the pump's state, not on the previous reading: a ramp reading between
    // the thresholds (93 W just before 2099 W) must not hide a start or a stop.
    boolean running = state.pumpRunning == true
    if (!running && currentPower > onThreshold) {
        handlePumpStarted(currentTime)
    } else if (running && currentPower < offThreshold) {
        handlePumpStopped(currentTime)
    } else if (running) {
        handlePumpRunning(currentTime)
    }
    // else: idle, and the reading is not above the on threshold

    state.previousPower = currentPower
}

// ==================== Pump State Logic ====================

private void handlePumpStarted(long currentTime) {
    state.pumpRunning = true
    state.pumpBegin = currentTime
    state.volumeBegin = readVolume()
    state.pumpCurrentDuration = 0

    // Compute tank usage since last cycle ended
    if (state.lastCycleVolumeAtEnd != null && state.volumeBegin != null) {
        BigDecimal tankUsage = (state.volumeBegin as BigDecimal) - (state.lastCycleVolumeAtEnd as BigDecimal)
        if (tankUsage >= 0) {
            state.totalTankUsage = ((state.totalTankUsage ?: 0.0) as BigDecimal) + tankUsage
            logInfo("Pump started (tank usage since last cycle: ${fmtVol(tankUsage)}L)")
        } else {
            logInfo("Pump started")
        }
    } else {
        logInfo("Pump started")
    }

    if (pumpActiveSwitch) pumpActiveSwitch.on()

    // Schedule emergency shutoff
    if (enableEmergencyShutoff != false) {
        int timeout = (emergencyTimeoutSeconds ?: 300) as int
        runIn(timeout, "emergencyShutoff")
        runEvery1Minute("pumpWatchdog")
        logSched("Emergency shutoff scheduled in ${timeout}s")
    }
}

private void handlePumpStopped(long currentTime) {
    state.pumpRunning = false

    // Cancel emergency timer
    unschedule("emergencyShutoff")
    unschedule("pumpWatchdog")

    if (pumpActiveSwitch) pumpActiveSwitch.off()

    // A throw past this point would drop the pumpRunning write above while the timers are already
    // gone, and the next cycle would then be timed from this one's start.
    try {
        recordCycle(currentTime)
    } catch (Exception e) {
        logError("Pump stopped, but recording the cycle failed: ${e.message}")
    }
}

private void recordCycle(long currentTime) {
    // Calculate cycle metrics
    long pumpBegin = (state.pumpBegin ?: currentTime) as long
    long durationMs = currentTime - pumpBegin
    BigDecimal durationSeconds = durationMs / 1000.0

    BigDecimal volumeEnd = readVolume()
    BigDecimal volumeBegin = state.volumeBegin as BigDecimal
    BigDecimal coincidentFlow = volumeDelta(volumeBegin, volumeEnd)

    BigDecimal coincidentLpm = 0.0
    if (durationMs > 0 && coincidentFlow > 0) {
        coincidentLpm = (coincidentFlow * 60000.0) / durationMs
    }

    // Store last run stats (raw values - format at display time only).
    // coincidentFlow = downstream draw measured during this pump's ON window;
    // it influences cycle duration (pump must offset both deficit and ongoing draw),
    // and is NOT a measurement of pump output.
    state.lastRunDuration = durationSeconds
    state.lastRunCoincidentFlow = coincidentFlow
    state.lastRunCoincidentLpm = coincidentLpm
    state.totalCoincidentFlow = ((state.totalCoincidentFlow ?: 0.0) as BigDecimal) + coincidentFlow
    state.lastCycleVolumeAtEnd = volumeEnd

    // Update running counters for aggregate statistics
    state.totalCycleCount = ((state.totalCycleCount ?: 0) as int) + 1
    state.totalPumpDurationS = ((state.totalPumpDurationS ?: 0.0) as BigDecimal) + durationSeconds
    state.totalPumpDurationSqS = ((state.totalPumpDurationSqS ?: 0.0) as BigDecimal) + (durationSeconds * durationSeconds)
    state.totalCoincidentFlowSq = ((state.totalCoincidentFlowSq ?: 0.0) as BigDecimal) + (coincidentFlow * coincidentFlow)
    if (!state.firstCycleDate) {
        state.firstCycleDate = formatDate(currentTime)
        state.firstCycleTimestamp = currentTime
    }

    logInfo("Pump stopped: ${fmtDec(durationSeconds)}s, coincident flow ${fmtVol(coincidentFlow)}L @ ${fmtDec(coincidentLpm)} LPM")

    // Append to CSV log
    if (enableCsvLogging != false) {
        appendToCsvLog(currentTime, durationSeconds, coincidentFlow, coincidentLpm, volumeBegin, volumeEnd)
    }

    // Add to cycle history (newest first, capped at 100)
    String dateStr = formatDate(currentTime)
    List<Map> history = (state.cycleHistory ?: []) as List<Map>
    history.add(0, [
        ts: currentTime,
        date: dateStr,
        durationS: durationSeconds,
        coincidentFlowL: coincidentFlow,
        coincidentLpm: coincidentLpm,
        volumeAtStart: volumeBegin,
        volumeAtEnd: volumeEnd
    ])
    if (history.size() > 100) {
        history = history.subList(0, 100)
    }
    state.cycleHistory = history

    // Update min/max statistics
    updateStatistics(durationMs, currentTime)
}

private void handlePumpRunning(long currentTime) {
    if (!state.pumpRunning) return
    long pumpBegin = (state.pumpBegin ?: currentTime) as long
    long durationMs = currentTime - pumpBegin
    state.pumpCurrentDuration = durationMs

    BigDecimal durationSeconds = durationMs / 1000.0
    logDebug("Pump running: ${fmtDec(durationSeconds)}s")

    // Redundant emergency check (defense-in-depth alongside scheduled callback)
    if (enableEmergencyShutoff != false) {
        int timeout = (emergencyTimeoutSeconds ?: 300) as int
        if (durationSeconds > timeout) {
            performEmergencyShutoff(durationSeconds)
        }
    }
}

void emergencyShutoff() {
    checkVersion()
    if (!state.pumpRunning) {
        logDebug("emergencyShutoff() called but pump is not running, ignoring")
        return
    }

    long durationMs = now() - (state.pumpBegin as long)
    BigDecimal durationSeconds = durationMs / 1000.0
    performEmergencyShutoff(durationSeconds)
}

private void performEmergencyShutoff(BigDecimal durationSeconds) {
    int timeout = (emergencyTimeoutSeconds ?: 300) as int

    // The pump goes off before anything else: a notification or leak sensor step that fails must
    // not stand between the limit and the off command.
    sendPumpOff()
    state.pumpRunning = false
    state.shutoffPending = [at: now(), attempts: 1]
    unschedule("emergencyShutoff")
    runEvery1Minute("pumpWatchdog")

    logError("EMERGENCY SHUTOFF: Pump has run for ${fmtDec(durationSeconds)}s (limit: ${timeout}s)")
    if (pumpActiveSwitch) pumpActiveSwitch.off()

    sendNotification("EMERGENCY STOP: Well pump has run for ${fmtDec(durationSeconds)}s, exceeding ${timeout}s limit")

    if (emergencyLeakSensor) {
        // Calling a command the device lacks throws; only virtual water sensors have wet().
        if (emergencyLeakSensor.hasCommand("wet")) {
            emergencyLeakSensor.wet()
            logInfo("Emergency leak sensor activated")
        } else {
            logWarn("${emergencyLeakSensor.displayName} has no wet command, so it was not set. Select a virtual water sensor.")
        }
    }
}

// Calling a command the device lacks throws in the app and would drop this run's state writes.
private void sendPumpOff() {
    if (pumpSwitch.hasCommand("off")) {
        pumpSwitch.off()
    } else {
        logError("Could not turn the pump off: ${pumpSwitch.displayName} has no off command")
    }
}

private void confirmShutoff(BigDecimal power) {
    state.remove("shutoffPending")
    unschedule("pumpWatchdog")
    logInfo("Emergency shutoff confirmed: pump at ${power}W")
}

// After an emergency shutoff, sends off again until the pump reads below the off threshold: every
// minute for SHUTOFF_MAX_ATTEMPTS attempts, then every SHUTOFF_SLOW_RESEND_MINUTES minutes. The
// shutoff state and the watchdog stay until the pump is seen off.
// Coexists with the platform's Command Retry (a per-device opt-in that resends a command the device
// did not act on): this loop resends only off, the same command the platform would retry, only while
// the pump still reads on (or has no reading), and at most once a minute, then once per 10 minutes,
// so the two can never send opposite commands, and an overlap only repeats an off.
private void retryShutoff() {
    Map pending = state.shutoffPending as Map
    BigDecimal power = currentPumpPower()
    if (power != null && power < ((powerOffThreshold ?: 10) as int)) {
        confirmShutoff(power)
        return
    }
    String reading = power == null ? "has no power reading" : "still draws ${power}W"
    int attempts = ((pending.attempts ?: 1) as int) + 1
    pending.attempts = attempts
    state.shutoffPending = pending
    String action = shutoffResendAction(attempts, SHUTOFF_MAX_ATTEMPTS, SHUTOFF_SLOW_RESEND_MINUTES)
    if (action == "wait") return
    if (action == "slow-first") {
        logError("Pump ${reading} after ${SHUTOFF_MAX_ATTEMPTS} off commands. Sending off every ${SHUTOFF_SLOW_RESEND_MINUTES} minutes until it reads off.")
    } else if (action == "send") {
        logWarn("Pump ${reading} after the emergency shutoff. Sending off again (attempt ${attempts} of ${SHUTOFF_MAX_ATTEMPTS}).")
    } else if (action == "slow-log") {
        logWarn("Pump ${reading} after the emergency shutoff. Sending off again (attempt ${attempts}).")
    }
    sendPumpOff()
    if (attempts == 3) {
        sendNotification("Well pump ${reading} after the emergency shutoff. Check the pump switch.")
    }
}

// What the watchdog does at a given attempt (the first off is attempt 1): "send" (and log) up to the
// cap; past it, a resend every slowEvery attempts: "slow-first" (log the error once), "slow-log" (one
// warning an hour), "slow" (silent); "wait" in between.
static String shutoffResendAction(int attempts, int maxAttempts, int slowEvery) {
    if (attempts <= maxAttempts) return "send"
    int past = attempts - maxAttempts
    if (past % slowEvery != 0) return "wait"
    if (past == slowEvery) return "slow-first"
    return (past % 60 == 0) ? "slow-log" : "slow"
}

// Checks the time limit every minute while the pump runs. The one-shot emergencyShutoff job is
// dropped when this singleThreaded app is held up for more than 120 s (as in a hub's startup
// rush, systemStart recovery included); the watchdog then shuts off at most a minute late.
// After a shutoff it keeps running until the pump is seen off.
void pumpWatchdog() {
    checkVersion()
    if (state.shutoffPending) {
        retryShutoff()
        return
    }
    if (!state.pumpRunning || enableEmergencyShutoff == false) {
        unschedule("pumpWatchdog")
        return
    }
    long elapsedMs = now() - (state.pumpBegin as long)
    if (elapsedMs > ((emergencyTimeoutSeconds ?: 300) as int) * 1000L) emergencyShutoff()
}

// ==================== Volume Tracking ====================

private long eventTimeMs(Event evt) {
    return (evt?.date?.time ?: now()) as long
}

void volumeHandler(Event evt) {
    checkVersion()
    logEvt("Volume event: ${evt.value}L")
}

// ==================== Water Flow Tracking ====================

void rateHandler(Event evt) {
    checkVersion()
    BigDecimal rate = 0
    try {
        rate = evt.value as BigDecimal
    } catch (Exception e) {
        logWarn("Could not parse rate value '${evt.value}': ${e.message}")
        return
    }

    logEvt("Rate event: ${rate} LPM (flowActive: ${state.flowActive})")

    if (rate > 0 && !state.flowActive) {
        // Flow just started
        state.flowActive = true
        state.flowBeginTime = eventTimeMs(evt)
        state.flowVolumeBegin = readVolume()
        if (flowIndicatorSwitch) flowIndicatorSwitch.on()
        logInfo("Water flow started")

    } else if (rate == 0 && state.flowActive) {
        // Flow just stopped
        state.flowActive = false
        if (flowIndicatorSwitch) flowIndicatorSwitch.off()

        long flowEnd = eventTimeMs(evt)
        BigDecimal volumeEnd = readVolume()
        BigDecimal volumeBegin = state.flowVolumeBegin as BigDecimal
        BigDecimal volumeDelivered = volumeDelta(volumeBegin, volumeEnd)

        long durationMs = flowEnd - ((state.flowBeginTime ?: flowEnd) as long)
        BigDecimal durationSeconds = durationMs / 1000.0

        // Store last flow stats (raw values - format at display time only)
        state.lastFlowDuration = durationSeconds
        state.lastFlowVolume = volumeDelivered
        state.totalFlowVolume = ((state.totalFlowVolume ?: 0.0) as BigDecimal) + volumeDelivered
        state.totalFlowEventCount = ((state.totalFlowEventCount ?: 0) as int) + 1

        logInfo("Water flow stopped: ${fmtVol(volumeDelivered)}L in ${fmtDec(durationSeconds)}s")

        // Append to flow CSV
        if (enableCsvLogging != false) {
            appendToFlowCsvLog(flowEnd, durationSeconds, volumeDelivered)
        }

        // Add to flow history (newest first, capped at 100)
        String dateStr = formatDate(flowEnd)
        List<Map> history = (state.flowHistory ?: []) as List<Map>
        history.add(0, [
            ts: flowEnd,
            date: dateStr,
            durationS: durationSeconds,
            volumeL: volumeDelivered
        ])
        if (history.size() > 100) {
            history = history.subList(0, 100)
        }
        state.flowHistory = history
    }
}

private void appendToFlowCsvLog(long timestamp, BigDecimal durationSeconds, BigDecimal volume) {
    String fileName = flowCsvFileName ?: "waterFlow.csv"
    String dateStr = formatDate(timestamp)
    String csvLine = "${dateStr},${durationSeconds},${volume}\n"

    appendCsvRow(fileName, "datetime,duration_s,volume_L\n", csvLine)
    logDebug("Appended flow event to ${fileName}")
}

// ==================== Volume and Flow ====================

// null when the meter has no reading: a 0.0 there would count the meter's whole total as one
// cycle's or one flow's volume.
private BigDecimal readVolume() {
    if (!waterMeter || !waterMeterAttribute) return 0.0
    Object value = waterMeter.currentValue(waterMeterAttribute)
    if (value == null) {
        logWarn("Could not read '${waterMeterAttribute}' from ${waterMeter.displayName}")
        return null
    }
    return value as BigDecimal
}

// The volume between two meter readings; 0 when either is missing or the meter went back.
@CompileStatic
static BigDecimal volumeDelta(BigDecimal begin, BigDecimal end) {
    if (begin == null || end == null) return 0.0G
    BigDecimal d = end - begin
    return d < 0 ? 0.0G : d
}

// ==================== Statistics ====================

private void updateStatistics(long durationMs, long currentTime) {
    String dateStr = formatDate(currentTime)

    if ((state.pumpTimeMax as long) == 0 || durationMs > (state.pumpTimeMax as long)) {
        state.pumpTimeMax = durationMs
        state.pumpTimeMaxDate = dateStr
        logInfo("New maximum pump run time: ${fmtDec(durationMs / 1000.0)}s")
    }

    if ((state.pumpTimeMin as long) == 0 || durationMs < (state.pumpTimeMin as long)) {
        state.pumpTimeMin = durationMs
        state.pumpTimeMinDate = dateStr
        logInfo("New minimum pump run time: ${fmtDec(durationMs / 1000.0)}s")
    }
}

/**
 * Compute statistics from the recent 100-entry cycle history window.
 * Returns median/mean/stddev for duration and volume.
 */
private Map computeCycleStats() {
    List<Map> history = (state.cycleHistory ?: []) as List<Map>
    int n = history.size()
    if (n == 0) return [:]

    List<BigDecimal> durations = history.collect { ((it as Map).durationS ?: 0) as BigDecimal }
    List<BigDecimal> coincidentFlows = history.collect { ((it as Map).coincidentFlowL ?: 0) as BigDecimal }

    // Median duration (SensorAggregatorChild pattern)
    List<BigDecimal> sortedDurations = new ArrayList<BigDecimal>(durations)
    Collections.sort(sortedDurations)
    BigDecimal medianDuration
    if (n % 2 == 0) {
        medianDuration = (sortedDurations[n.intdiv(2) - 1] + sortedDurations[n.intdiv(2)]) / 2.0
    } else {
        medianDuration = sortedDurations[n.intdiv(2)]
    }

    // Median coincident flow
    List<BigDecimal> sortedCoincident = new ArrayList<BigDecimal>(coincidentFlows)
    Collections.sort(sortedCoincident)
    BigDecimal medianCoincident
    if (n % 2 == 0) {
        medianCoincident = (sortedCoincident[n.intdiv(2) - 1] + sortedCoincident[n.intdiv(2)]) / 2.0
    } else {
        medianCoincident = sortedCoincident[n.intdiv(2)]
    }

    // Mean and stddev for duration
    BigDecimal sumDuration = 0.0
    durations.each { sumDuration += it }
    BigDecimal meanDuration = sumDuration / n
    BigDecimal varianceDuration = 0.0
    durations.each { varianceDuration += (it - meanDuration) * (it - meanDuration) }
    varianceDuration = varianceDuration / n
    BigDecimal stddevDuration = Math.sqrt(varianceDuration as double) as BigDecimal

    // Mean and stddev for coincident flow
    BigDecimal sumCoincident = 0.0
    coincidentFlows.each { sumCoincident += it }
    BigDecimal meanCoincident = sumCoincident / n
    BigDecimal varianceCoincident = 0.0
    coincidentFlows.each { varianceCoincident += (it - meanCoincident) * (it - meanCoincident) }
    varianceCoincident = varianceCoincident / n
    BigDecimal stddevCoincident = Math.sqrt(varianceCoincident as double) as BigDecimal

    // Tank working volume — mean draw between adjacent cycles in the in-memory window.
    // history is newest-first, so each pair (newer, older) contributes
    // newer.volumeAtStart - older.volumeAtEnd. Negative gaps (meter rollback) are skipped.
    BigDecimal tankUsageSum = 0.0
    int tankUsageN = 0
    for (int i = 0; i < n - 1; i++) {
        Map newer = history[i] as Map
        Map older = history[i + 1] as Map
        if (newer.volumeAtStart == null || older.volumeAtEnd == null) continue
        BigDecimal gap = (newer.volumeAtStart as BigDecimal) - (older.volumeAtEnd as BigDecimal)
        if (gap >= 0) {
            tankUsageSum += gap
            tankUsageN++
        }
    }
    BigDecimal meanTankWorkingVolume = tankUsageN > 0 ? (tankUsageSum / tankUsageN) : 0.0 as BigDecimal

    return [
        recentCount: n,
        medianDurationS: medianDuration,
        meanDurationS: meanDuration,
        stddevDurationS: stddevDuration,
        medianCoincidentFlowL: medianCoincident,
        meanCoincidentFlowL: meanCoincident,
        stddevCoincidentFlowL: stddevCoincident,
        meanTankWorkingVolumeL: meanTankWorkingVolume,
        tankWorkingVolumeCount: tankUsageN,
    ]
}

/**
 * Compute all-time statistics from running counters.
 */
private Map computeAllTimeStats() {
    int totalCycles = (state.totalCycleCount ?: 0) as int
    if (totalCycles == 0) return [:]

    BigDecimal totalDuration = (state.totalPumpDurationS ?: 0.0) as BigDecimal
    BigDecimal totalDurationSq = (state.totalPumpDurationSqS ?: 0.0) as BigDecimal
    BigDecimal totalCoincident = (state.totalCoincidentFlow ?: 0.0) as BigDecimal
    BigDecimal totalCoincidentSq = (state.totalCoincidentFlowSq ?: 0.0) as BigDecimal

    BigDecimal meanDuration = totalDuration / totalCycles
    BigDecimal varianceDuration = (totalDurationSq / totalCycles) - (meanDuration * meanDuration)
    if (varianceDuration < 0) varianceDuration = 0.0
    BigDecimal stddevDuration = Math.sqrt(varianceDuration as double) as BigDecimal

    BigDecimal meanCoincident = totalCoincident / totalCycles
    BigDecimal varianceCoincident = (totalCoincidentSq / totalCycles) - (meanCoincident * meanCoincident)
    if (varianceCoincident < 0) varianceCoincident = 0.0
    BigDecimal stddevCoincident = Math.sqrt(varianceCoincident as double) as BigDecimal

    BigDecimal cyclesPerDay = 0.0
    if (state.firstCycleTimestamp && (state.firstCycleTimestamp as long) > 0) {
        long elapsed = (now() - (state.firstCycleTimestamp as long)).intdiv(86400000L) as long
        long daysSinceFirst = elapsed > 1 ? elapsed : 1
        cyclesPerDay = (totalCycles as BigDecimal) / (daysSinceFirst as BigDecimal)
    }

    return [
        totalCycles: totalCycles,
        totalFlowEvents: (state.totalFlowEventCount ?: 0) as int,
        totalCoincidentFlowL: totalCoincident,
        totalTankUsageL: (state.totalTankUsage ?: 0.0) as BigDecimal,
        totalFlowVolumeL: (state.totalFlowVolume ?: 0.0) as BigDecimal,
        totalPumpDurationS: totalDuration,
        meanDurationS: meanDuration,
        stddevDurationS: stddevDuration,
        meanCoincidentFlowL: meanCoincident,
        stddevCoincidentFlowL: stddevCoincident,
        cyclesPerDay: cyclesPerDay,
        longestRunS: ((state.pumpTimeMax ?: 0) as long) / 1000.0 as BigDecimal,
        longestRunDate: state.pumpTimeMaxDate ?: "",
        shortestRunS: ((state.pumpTimeMin ?: 0) as long) / 1000.0 as BigDecimal,
        shortestRunDate: state.pumpTimeMinDate ?: "",
        firstCycleDate: state.firstCycleDate ?: "",
        firstCycleTs: (state.firstCycleTimestamp ?: 0) as long,
    ]
}

/**
 * Group history entries by day for daily summaries.
 * Keys by tz-local yyyy-MM-dd derived from each entry's `ts`; emits `ts` (start-of-day epoch ms)
 * so consumers can format the label themselves without parsing date strings.
 */
private List<Map> computeDailySummaries(List<Map> history, String volumeKey) {
    if (!history) return []
    Map<String, Map> byDay = [:]
    history.each { Map entry ->
        Long entryTs = entry.ts as Long
        if (entryTs == null) return
        String day = new Date(entryTs).format("yyyy-MM-dd", location.timeZone)
        Map daySummary = byDay.get(day)
        if (!daySummary) {
            // Use this entry's ts as a representative timestamp within the day — sufficient for chart labels;
            // consumers should format with the hub's tz (or accept locale browser tz).
            daySummary = [ts: entryTs, date: day, count: 0, totalVolumeL: 0.0 as BigDecimal, totalDurationS: 0.0 as BigDecimal]
            byDay[day] = daySummary
        }
        daySummary.count = (daySummary.count as int) + 1
        daySummary.totalVolumeL = (daySummary.totalVolumeL as BigDecimal) + ((entry[volumeKey] ?: 0) as BigDecimal)
        daySummary.totalDurationS = (daySummary.totalDurationS as BigDecimal) + ((entry.durationS ?: 0) as BigDecimal)
    }
    return byDay.values().toList().sort { a, b -> (b as Map).ts <=> (a as Map).ts }
}

/**
 * Bucket flow-event volumes into hourly windows over the past `hoursWindow` hours
 * (anchored to the start of the current local-time hour). Returns one entry per
 * hour, oldest first, even for hours with no activity (volumeL=0, count=0).
 */
private List<Map> computeHourlyConsumption(int hoursWindow) {
    long bucketMs = 3600000L
    TimeZone tz = location?.timeZone ?: TimeZone.getDefault()
    Calendar cal = Calendar.getInstance(tz)
    cal.setTimeInMillis(now())
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    long currentHourStart = cal.getTimeInMillis()
    long windowStart = currentHourStart - (hoursWindow - 1) * bucketMs

    List<Map> buckets = new ArrayList<Map>(hoursWindow)
    for (int i = 0; i < hoursWindow; i++) {
        long ts = windowStart + i * bucketMs
        buckets.add([ts: ts, volumeL: 0.0 as BigDecimal, count: 0])
    }

    List<Map> flowHistory = (state.flowHistory ?: []) as List<Map>
    flowHistory.each { Map entry ->
        Long ts = entry.ts as Long
        if (ts == null || ts < windowStart) return
        long idx = (ts - windowStart).intdiv(bucketMs)
        if (idx < 0 || idx >= hoursWindow) return
        Map bucket = buckets[idx as int]
        bucket.volumeL = (bucket.volumeL as BigDecimal) + ((entry.volumeL ?: 0) as BigDecimal)
        bucket.count = (bucket.count as int) + 1
    }
    return buckets
}

/**
 * Bucket pump cycles by hour-of-day (0-23) for peak usage analysis.
 */
private Map<Integer, Integer> computeHourlyDistribution() {
    List<Map> history = (state.cycleHistory ?: []) as List<Map>
    Map<Integer, Integer> hourCounts = [:]
    for (int h = 0; h < 24; h++) { hourCounts[h] = 0 }
    history.each { Map entry ->
        Long entryTs = entry.ts as Long
        if (entryTs == null) return
        int hour = (new Date(entryTs).format("HH", location.timeZone)) as int
        hourCounts[hour] = (hourCounts[hour] ?: 0) + 1
    }
    return hourCounts
}

/**
 * Schema migrations, idempotent per version gate.
 *   v1 — seed running counters from pre-existing history.
 *   v2 — backfill epoch-ms `ts` on history entries (previously only `date` strings).
 */
private void migrateRunningCounters() {
    int currentVersion = (state.statsVersion ?: 0) as int

    if (currentVersion < 1) {
        List<Map> history = (state.cycleHistory ?: []) as List<Map>
        if (history) {
            int count = history.size()
            BigDecimal totalDur = 0.0
            BigDecimal totalDurSq = 0.0
            BigDecimal totalVolSq = 0.0

            history.each { Map entry ->
                BigDecimal dur = (entry.durationS ?: 0) as BigDecimal
                BigDecimal vol = (entry.volumeL ?: 0) as BigDecimal
                totalDur += dur
                totalDurSq += (dur * dur)
                totalVolSq += (vol * vol)
            }

            if ((state.totalCycleCount ?: 0) as int == 0) {
                state.totalCycleCount = count
                state.totalPumpDurationS = totalDur
                state.totalPumpDurationSqS = totalDurSq
                state.totalVolumeSq = totalVolSq
            }

            if (!state.firstCycleDate && history.size() > 0) {
                Map oldest = history.last() as Map
                state.firstCycleDate = oldest.date as String
                try {
                    state.firstCycleTimestamp = Date.parse("yyyy-MM-dd HH:mm:ss", oldest.date as String).getTime()
                } catch (Exception e) {
                    state.firstCycleTimestamp = 0
                }
            }
        }

        List<Map> flowHistory = (state.flowHistory ?: []) as List<Map>
        if (flowHistory && ((state.totalFlowEventCount ?: 0) as int) == 0) {
            state.totalFlowEventCount = flowHistory.size()
        }

        state.statsVersion = 1
        logCfg("Running counters migrated from history (${(state.cycleHistory ?: []).size()} cycles, ${(state.flowHistory ?: []).size()} flow events)")
    }

    // v2 timestamp backfill — idempotent, runs on every initialize() until no work remains.
    // Detects entries with `date` but no `ts`; the loop becomes a no-op once all entries carry ts.
    backfillHistoryTimestamps()

    // v3 field rename: `volumeL`/`avgLpm` → `coincidentFlowL`/`coincidentLpm` on cycle entries.
    // Also migrates `state.totalVolume`/`state.totalVolumeSq`/`state.lastRunVolume`/`state.lastRunAvgLpm`
    // to their `Coincident…` counterparts, and drops settings for the removed flow-alert feature.
    renameCoincidentFlowFields()

    // v4 logging refactor: convert the old `logLevel` enum to the project-standard three bools.
    migrateLogSettings()
}

/**
 * Backfill `ts` (epoch ms) on history entries that only carry `date` strings.
 * Idempotent: skip-if-already-present per entry, log a single summary line each call.
 */
private void backfillHistoryTimestamps() {
    List<Map> cycleHistory = (state.cycleHistory ?: []) as List<Map>
    int cycleNeed = cycleHistory.count { Map e -> e.ts == null && e.date } as int
    int flowNeed = 0
    List<Map> flowHistory = (state.flowHistory ?: []) as List<Map>
    flowNeed = flowHistory.count { Map e -> e.ts == null && e.date } as int

    if (cycleNeed == 0 && flowNeed == 0) return

    int cycleDone = 0
    int cycleFail = 0
    List<Map> migratedCycles = []
    for (Map entry : cycleHistory) {
        if (entry.ts != null || !entry.date) {
            migratedCycles.add(entry)
            continue
        }
        long ts = parseHistoryDate(entry.date as String)
        if (ts > 0) {
            cycleDone++
            migratedCycles.add(entry + [ts: ts])
        } else {
            cycleFail++
            migratedCycles.add(entry)
        }
    }
    state.cycleHistory = migratedCycles

    int flowDone = 0
    int flowFail = 0
    List<Map> migratedFlow = []
    for (Map entry : flowHistory) {
        if (entry.ts != null || !entry.date) {
            migratedFlow.add(entry)
            continue
        }
        long ts = parseHistoryDate(entry.date as String)
        if (ts > 0) {
            flowDone++
            migratedFlow.add(entry + [ts: ts])
        } else {
            flowFail++
            migratedFlow.add(entry)
        }
    }
    state.flowHistory = migratedFlow

    logWarn("ts backfill — cycles ${cycleDone}/${cycleNeed} (failed ${cycleFail}), flow ${flowDone}/${flowNeed} (failed ${flowFail})")
}

private long parseHistoryDate(String s) {
    if (!s) return 0L
    try {
        return Date.parse("yyyy-MM-dd HH:mm:ss", s).getTime()
    } catch (Exception e) {
        logWarn("failed to parse history date '${s}': ${e.message}")
        return 0L
    }
}

/**
 * v3 migration: rename pump-cycle "volume" fields to "coincident flow" since the meter
 * measures downstream draw, not pump output. Idempotent.
 */
private void renameCoincidentFlowFields() {
    boolean changed = false

    // Running counters — copy each old key (if still present) into the new key, then drop the old.
    // Idempotent: after first successful run the old keys are gone and subsequent runs no-op.
    if (state.totalVolume != null) {
        state.totalCoincidentFlow = state.totalVolume
        state.remove('totalVolume')
        changed = true
    }
    if (state.totalVolumeSq != null) {
        state.totalCoincidentFlowSq = state.totalVolumeSq
        state.remove('totalVolumeSq')
        changed = true
    }
    if (state.lastRunVolume != null) {
        state.lastRunCoincidentFlow = state.lastRunVolume
        state.remove('lastRunVolume')
        changed = true
    }
    if (state.lastRunAvgLpm != null) {
        state.lastRunCoincidentLpm = state.lastRunAvgLpm
        state.remove('lastRunAvgLpm')
        changed = true
    }

    // Cycle history entries
    List<Map> cycleHistory = (state.cycleHistory ?: []) as List<Map>
    int renamed = 0
    List<Map> migrated = []
    for (Map entry : cycleHistory) {
        boolean hasOld = entry.volumeL != null || entry.avgLpm != null
        boolean hasNew = entry.coincidentFlowL != null
        if (hasOld && !hasNew) {
            Map newEntry = new LinkedHashMap(entry)
            newEntry.coincidentFlowL = entry.volumeL
            newEntry.coincidentLpm = entry.avgLpm
            newEntry.remove('volumeL')
            newEntry.remove('avgLpm')
            migrated.add(newEntry)
            renamed++
        } else {
            migrated.add(entry)
        }
    }
    if (renamed > 0) {
        state.cycleHistory = migrated
        changed = true
    }

    // Drop obsolete flow-alert settings (the feature was removed in 0.4.0).
    ['enableFlowAlerts', 'baseAlertTimeSeconds', 'flowThreshold1', 'flowThreshold2', 'flowThreshold3', 'flowBonusSeconds'].each { String name ->
        if (settings[name] != null) {
            app.removeSetting(name)
            changed = true
        }
    }

    if (changed) {
        logWarn("v3 rename — coincident-flow fields migrated (${renamed} cycle entries)")
    }
}

/**
 * v4 migration: convert the legacy `logLevel` enum setting into the
 * standard `txtEnable` / `debugEnable` / `traceEnable` booleans. Idempotent.
 */
private void migrateLogSettings() {
    if (settings.logLevel == null) return
    String level = settings.logLevel as String
    boolean txt = level in ['info', 'debug']
    boolean dbg = level == 'debug'
    app.updateSetting('txtEnable', [type: 'bool', value: txt])
    app.updateSetting('debugEnable', [type: 'bool', value: dbg])
    app.removeSetting('logLevel')
    logWarn("v4 log settings migrated (logLevel='${level}' → txtEnable=${txt}, debugEnable=${dbg})")
}

// ==================== API Endpoints ====================

Map getDashboardHtml() {
    checkVersion()
    String html = null
    try {
        byte[] bytes = safeDownloadHubFile(DASHBOARD_FILE)
        if (bytes) html = new String(bytes, 'UTF-8')
    } catch (Exception ignored) {}

    // Never wait on GitHub here: the app is singleThreaded, so a blocking download would hold up
    // every pump and meter event behind it. Serve what is on the hub and fetch in the background.
    if (html == null) {
        autoSyncUI()
        return render(status: 200, contentType: 'text/html', data: "<html><head><meta http-equiv='refresh' content='10'></head><body>" +
            "Downloading the dashboard from GitHub; this page reloads every 10 s. If it never appears, upload " +
            "<code>${DASHBOARD_FILE}</code> to the hub File Manager and check the hub logs.</body></html>")
    }
    if (!html.contains("const CODE_VERSION = '${CODE_VERSION}'")) autoSyncUI()
    html = html.replaceAll('\\$\\{access_token\\}', state.accessToken ?: '')
    return render(status: 200, contentType: 'text/html', data: html)
}

Map getChartJs() {
    checkVersion()
    try {
        byte[] bytes = safeDownloadHubFile(CHARTJS_FILE)
        if (bytes) {
            return render(status: 200, contentType: 'application/javascript', data: new String(bytes, 'UTF-8'))
        }
    } catch (Exception ignored) {}
    return render(status: 404, contentType: 'text/plain', data: "Chart.js not found. Upload ${CHARTJS_FILE} to File Manager.")
}

Map getStatusJson() {
    checkVersion()
    Hub hub = location.hubs ? location.hubs[0] : null
    Map status = [
        pumpRunning: state.pumpRunning ?: false,
        flowActive: state.flowActive ?: false,
        currentPowerW: pumpSwitch?.currentValue("power"),
        currentVolumeL: waterMeter?.currentValue(waterMeterAttribute ?: "volume"),
        pumpBeginTimestamp: state.pumpRunning ? (state.pumpBegin as long) : null,
        lastRunDurationS: state.lastRunDuration,
        lastRunCoincidentFlowL: state.lastRunCoincidentFlow,
        lastRunCoincidentLpm: state.lastRunCoincidentLpm,
        lastFlowDurationS: state.lastFlowDuration,
        lastFlowVolumeL: state.lastFlowVolume,
        pumpDeviceName: pumpSwitch?.displayName ?: "",
        pumpDeviceId: pumpSwitch?.id as Long,
        meterDeviceName: waterMeter?.displayName ?: "",
        meterDeviceId: waterMeter?.id as Long,
        meterVolumeAttr: (waterMeterAttribute ?: "volume"),
        pumpSwitchState: pumpSwitch?.currentValue("switch"),
        flowTrackingEnabled: enableFlowTracking != false,
        hubName: hub?.name,
        hubFirmware: hub?.firmwareVersionString,
        appVersion: CODE_VERSION,
        uiVersion: getUIVersion(),
        uiSyncError: state.uiSyncError,
        timestamp: now()
    ]
    return render(status: 200, contentType: 'application/json', data: JsonOutput.toJson(status))
}

Map getCyclesJson() {
    checkVersion()
    List<Map> history = (state.cycleHistory ?: []) as List<Map>
    List<Map> enriched = []
    for (int i = 0; i < history.size(); i++) {
        Map entry = history[i] as Map
        Map nextEntry = (i + 1 < history.size()) ? history[i + 1] as Map : null
        BigDecimal tankUsage = null
        if (nextEntry != null && entry.volumeAtStart != null && nextEntry.volumeAtEnd != null) {
            BigDecimal gap = (entry.volumeAtStart as BigDecimal) - (nextEntry.volumeAtEnd as BigDecimal)
            if (gap >= 0) tankUsage = gap
        }
        enriched.add(entry + [tankUsageL: tankUsage])
    }
    return render(status: 200, contentType: 'application/json', data: JsonOutput.toJson(enriched))
}

Map getFlowJson() {
    checkVersion()
    return render(status: 200, contentType: 'application/json',
        data: JsonOutput.toJson(state.flowHistory ?: []))
}

Map getStatsJson() {
    checkVersion()
    Map allTime = computeAllTimeStats()
    Map recentCycle = computeCycleStats()
    List<Map> dailyCycles = computeDailySummaries((state.cycleHistory ?: []) as List<Map>, 'coincidentFlowL')
    List<Map> dailyFlow = computeDailySummaries((state.flowHistory ?: []) as List<Map>, 'volumeL')
    Map<Integer, Integer> hourly = computeHourlyDistribution()

    long cutoff24h = now() - 24L * 3600000L
    long cutoff7d  = now() - 7L * 24L * 3600000L
    List<Map> fh = (state.flowHistory ?: []) as List<Map>
    List<Map> flowEvents24h = fh.findAll { Map e -> (e.ts as Long) != null && (e.ts as Long) >= cutoff24h }
    List<Map> flowEvents7d  = fh.findAll { Map e -> (e.ts as Long) != null && (e.ts as Long) >= cutoff7d  }
    List<Map> ch = (state.cycleHistory ?: []) as List<Map>
    List<Map> cycleEvents24h = ch.findAll { Map e -> (e.ts as Long) != null && (e.ts as Long) >= cutoff24h }
    List<Map> cycleEvents7d  = ch.findAll { Map e -> (e.ts as Long) != null && (e.ts as Long) >= cutoff7d  }

    Map stats = [
        allTime: allTime,
        recentWindow: recentCycle,
        dailyCycleSummaries: dailyCycles,
        dailyFlowSummaries: dailyFlow,
        hourlyDistribution: hourly,
        hourlyConsumption24h: computeHourlyConsumption(24),
        hourlyConsumption7d:  computeHourlyConsumption(168),
        flowEvents24h: flowEvents24h,
        flowEvents7d:  flowEvents7d,
        cycleEvents24h: cycleEvents24h,
        cycleEvents7d:  cycleEvents7d
    ]
    return render(status: 200, contentType: 'application/json', data: JsonOutput.toJson(stats))
}

Map getCyclesCsv() {
    checkVersion()
    String fileName = csvFileName ?: "pumpCycles.csv"
    try {
        byte[] bytes = safeDownloadHubFile(fileName)
        String csv = bytes ? new String(bytes, 'UTF-8') : "datetime,duration_s,coincident_flow_L,coincident_lpm,vol_at_start,vol_at_end\n"
        return render(status: 200, contentType: 'text/csv', data: csv)
    } catch (Exception e) {
        return render(status: 500, contentType: 'text/plain', data: "Error: ${e.message}")
    }
}

Map getFlowCsv() {
    checkVersion()
    String fileName = flowCsvFileName ?: "waterFlow.csv"
    try {
        byte[] bytes = safeDownloadHubFile(fileName)
        String csv = bytes ? new String(bytes, 'UTF-8') : "datetime,duration_s,volume_L\n"
        return render(status: 200, contentType: 'text/csv', data: csv)
    } catch (Exception e) {
        return render(status: 500, contentType: 'text/plain', data: "Error: ${e.message}")
    }
}

// ==================== CSV Logging ====================

private void appendToCsvLog(long timestamp, BigDecimal durationSeconds, BigDecimal coincidentFlow, BigDecimal coincidentLpm,
                             BigDecimal volumeAtStart, BigDecimal volumeAtEnd) {
    String fileName = csvFileName ?: "pumpCycles.csv"
    String dateStr = formatDate(timestamp)
    String csvLine = "${dateStr},${durationSeconds},${coincidentFlow},${coincidentLpm},${volumeAtStart == null ? '' : volumeAtStart},${volumeAtEnd == null ? '' : volumeAtEnd}\n"

    appendCsvRow(fileName, "datetime,duration_s,coincident_flow_L,coincident_lpm,vol_at_start,vol_at_end\n", csvLine)
    logDebug("Appended pump cycle to ${fileName}")
}

// ==================== GitHub version probe ====================

// Called by githubVersionCallback. The dashboard reads the version from /api/status, so there
// is no label to refresh.
private void refreshUpdateLabel() { }

// Returns the last version seen on GitHub at once, and asks GitHub again at most once an hour.
// The hour counts from the request, so a failed request or a lost callback waits for the next
// hour instead of retrying on every call, and no in-flight flag can stay stuck.
String checkGithubVersion() {
    long last = (state.lastGithubVersionCheck ?: 0L) as long
    if (now() - last >= 3600000L) {
        state.lastGithubVersionCheck = now()
        asynchttpGet('githubVersionCallback', [uri: IMPORT_URL_APP, contentType: "text/plain", timeout: 10])
    }
    return state.lastGithubVersion as String
}

void githubVersionCallback(resp, data) {
    if (resp.hasError() || resp.status != 200) {
        logNet "GitHub version check failed: HTTP ${resp.status}"
        return
    }
    java.util.regex.Matcher m = ((resp.data?.toString() ?: '') =~ /CODE_VERSION\s*=\s*"([^"]+)"/)
    if (m.find()) {
        state.lastGithubVersion = m.group(1)
        refreshUpdateLabel()
    }
}

// Reads CODE_VERSION from the dashboard HTML in File Manager. Not cached — direct uploads
// (File Manager uploads from any tool or the UI) bypass any invalidation hook we could install,
// so a cache would go stale silently. /api/status polling is infrequent enough that the
// re-read cost is invisible.
String getUIVersion() {
    try {
        byte[] bytes = downloadHubFile(DASHBOARD_FILE)
        if (bytes) {
            String html = new String(bytes, "UTF-8")
            java.util.regex.Matcher m = (html =~ /const CODE_VERSION = '([^']+)'/)
            if (m.find()) return m.group(1)
        }
    } catch (Exception e) {
        logDebug("getUIVersion error: ${e.message}")
    }
    return "Unknown"
}

// Lexical-by-component compare of dotted version strings; returns true iff v1 > v2.
boolean isNewerVersion(String v1, String v2) {
    if (!v1 || !v2 || v1 == "Unknown" || v2 == "Unknown") return false
    List v1p = v1.tokenize('.'), v2p = v2.tokenize('.')
    for (int i = 0; i < Math.max(v1p.size(), v2p.size()); i++) {
        String s1 = i < v1p.size() ? v1p[i] : "0"
        String s2 = i < v2p.size() ? v2p[i] : "0"
        int n1 = s1.isInteger() ? s1.toInteger() : 0
        int n2 = s2.isInteger() ? s2.toInteger() : 0
        if (n1 > n2) return true
        if (n1 < n2) return false
    }
    return false
}

Map getVersionJson() {
    checkVersion()
    String latest = checkGithubVersion()
    Map payload = [
        currentVersion: CODE_VERSION,
        latestVersion: latest,
        updateAvailable: latest ? isNewerVersion(latest, CODE_VERSION) : false,
        lastChecked: (state.lastGithubVersionCheck ?: 0L) as long
    ]
    return render(status: 200, contentType: 'application/json', data: JsonOutput.toJson(payload))
}

// Manual UI sync trigger — the SPA's sync button POSTs here. Starts the download and returns;
// the SPA polls /api/status until uiVersion matches or uiSyncError is set.
Map apiSyncUI() {
    checkVersion()
    logInfo("Manual UI sync requested via /api/ui/sync")
    syncUI(true)
    Map payload = [success: true, pending: true, version: CODE_VERSION]
    return render(status: 200, contentType: 'application/json', data: JsonOutput.toJson(payload))
}

// ==================== Dashboard auto-sync from GitHub ====================

// Async UI sync — used by lifecycle paths (installed/updated → runIn(1, 'syncUIForced')), the
// daily off-peak schedule, the /dashboard endpoint and /api/ui/sync. The callback validates
// content before writing.
void syncUI(boolean force = false) {
    if (!force && state.lastInstalledVersion == CODE_VERSION) {
        long lastCheck = (state.lastUIUpdateCheck ?: 0L) as long
        if (now() - lastCheck < 86400000L) return
    }
    String key = app.id as String
    Long pendingAt = uiSyncPending[key]
    if (pendingAt != null && now() - pendingAt < UI_SYNC_TIMEOUT_MS) {
        logDebug("UI sync already in progress")
        return
    }
    uiSyncPending[key] = now()
    state.remove('uiSyncError')
    logInfo("Syncing dashboard UI from GitHub (async)...")
    asynchttpGet('syncUICallback', [uri: IMPORT_URL_WEB, contentType: "text/plain", timeout: 30])
}

// Started by /dashboard when the file is missing or doesn't match the app; rate-limited so
// reloads during an outage, or before the matching UI is on GitHub, don't refetch each time.
private void autoSyncUI() {
    if (now() - ((state.lastUIAutoSync ?: 0L) as long) < UI_AUTO_SYNC_INTERVAL_MS) return
    state.lastUIAutoSync = now()
    syncUI(true)
}

void syncUICallback(resp, data) {
    checkVersion()
    uiSyncPending.remove(app.id as String)
    if (resp.hasError()) {
        uiSyncFailed("HTTP error: ${resp.getErrorMessage()}")
        return
    }
    if (resp.status != 200) {
        uiSyncFailed("HTTP ${resp.status}")
        return
    }
    String text
    try {
        text = resp.data ?: ""
    } catch (Exception e) {
        uiSyncFailed("unreadable response: ${e.message}")
        return
    }
    if (!processSyncUIResponse(text)) state.uiSyncError = "download rejected; the matching version may not be on GitHub yet"
}

private void uiSyncFailed(String msg) {
    logWarn("Async UI sync failed: ${msg}")
    state.uiSyncError = msg
}

void scheduledUISync() {
    checkVersion()
    syncUI(false)
}

void syncUIForced() {
    checkVersion()
    syncUI(true)
}

// Validates downloaded HTML — must look like our dashboard AND carry a CODE_VERSION matching
// this app's CODE_VERSION — before writing to File Manager. Prevents loading a partial body
// or an in-progress GitHub commit where APP and UI haven't been bumped together yet.
private boolean processSyncUIResponse(String htmlText) {
    if (!htmlText || !htmlText.contains(APP_NAME)) {
        logWarn("UI sync rejected: downloaded content does not look like the ${APP_NAME} dashboard")
        return false
    }
    if (!htmlText.contains("const CODE_VERSION = '${CODE_VERSION}'")) {
        logWarn("UI sync rejected: GitHub UI version does not match App v${CODE_VERSION}")
        return false
    }
    try {
        uploadHubFile(DASHBOARD_FILE, htmlText.getBytes("UTF-8"))
    } catch (Exception e) {
        logWarn("UI sync upload failed: ${e.message}")
        return false
    }
    state.lastInstalledVersion = CODE_VERSION
    state.lastUIUpdateCheck = now()
    logVer("Dashboard UI updated from GitHub to match App v${CODE_VERSION} (${htmlText.length()} bytes)")
    return true
}

private byte[] safeDownloadHubFile(String fileName) {
    for (int i = 1; i <= 3; i++) {
        try {
            return downloadHubFile(fileName)
        } catch (AccessDeniedException ex) {
            logWarn("Failed to download ${fileName}: ${ex.message}. Retrying (${i} / 3) ...")
            pauseExecution(500)
        } catch (NoSuchFileException ex) {
            return null   // not written yet (thrown from 2.5.3.105; earlier firmware returns null)
        }
    }
    logError("Failed to download ${fileName} after 3 attempts")
    return null
}

// Reads a file result as content, absent (nothing to lose, start a new file) or failed (the
// file may exist, so nothing may be written over it). errorClass is the exception's toString() (class name first),
// null when the call returned. A missing file throws NoSuchFileException or returns null
// depending on firmware; a busy file throws AccessDeniedException.
static String classifyFileRead(String errorClass, byte[] bytes) {
    if (errorClass == null) return (bytes == null || bytes.length == 0) ? "absent" : "content"
    return errorClass.startsWith("java.nio.file.NoSuchFileException") ? "absent" : "failed"
}

// Adds one row to a CSV file (the hub has no append). Never throws and stays within the 3 x 500 ms
// retry of safeDownloadHubFile. When the file cannot be read the row is dropped and an error
// logged, because uploading a header and one row would replace the history.
private void appendCsvRow(String fileName, String header, String csvLine) {
    String errorClass = null
    String errorMsg = null
    byte[] bytes = null
    for (int i = 1; i <= 3; i++) {
        errorClass = null
        try {
            bytes = downloadHubFile(fileName)
            break
        } catch (AccessDeniedException ex) {
            errorClass = ex.toString()
            errorMsg = ex.message
            logWarn("Failed to download ${fileName}: ${ex.message}. Retrying (${i} / 3) ...")
            if (i < 3) pauseExecution(500)
        } catch (Exception ex) {
            errorClass = ex.toString()
            errorMsg = ex.message
            break
        }
    }
    String status = classifyFileRead(errorClass, bytes)
    if (status == "failed") {
        logError("Skipping write to ${fileName}, could not read it (${errorMsg ?: errorClass}). Row lost: ${csvLine.trim()}")
        return
    }
    String existingData = (status == "content") ? new String(bytes, 'UTF-8') : header
    safeUploadHubFile(fileName, (existingData + csvLine).getBytes('UTF-8'))
}

private void safeUploadHubFile(String fileName, byte[] bytes) {
    for (int i = 1; i <= 3; i++) {
        try {
            uploadHubFile(fileName, bytes)
            return
        } catch (AccessDeniedException ex) {
            logWarn("Failed to upload ${fileName}: ${ex.message}. Retrying (${i} / 3) ...")
            pauseExecution(500)
        } catch (Exception ex) {
            // A rejected file name and other permanent failures: a retry would not help.
            logError("Failed to upload ${fileName}: ${ex.message}")
            return
        }
    }
    logError("Failed to upload ${fileName} after 3 attempts - possible data loss")
}

// ==================== Status Display ====================

private String getStatusText() {
    StringBuilder status = new StringBuilder()

    // Pump state
    if (state.pumpRunning) {
        status.append("<b style='color:var(--hubitat-validation-color, #d32f2f)'>PUMP RUNNING</b>")
        if (state.pumpBegin) {
            BigDecimal elapsed = (now() - (state.pumpBegin as long)) / 1000.0
            status.append(" (${fmtDec(elapsed)}s)")
        }
        status.append("<br/>")
    } else if (state.shutoffPending) {
        status.append("<b style='color:var(--hubitat-validation-color, #d32f2f)'>EMERGENCY SHUTOFF SENT, PUMP NOT SEEN OFF YET</b><br/>")
    } else {
        status.append("<b style='color:var(--hubitat-success-color, #356700)'>PUMP IDLE</b><br/>")
    }

    // Flow state
    if (enableFlowTracking != false) {
        if (state.flowActive) {
            status.append("<b style='color:var(--hubitat-link-color, #1a77c9)'>WATER FLOWING</b><br/>")
        } else {
            status.append("<b style='color:var(--text-color-secondary)'>NO FLOW</b><br/>")
        }
    }

    // Last pump run details
    if (state.lastRunDuration && (state.lastRunDuration as BigDecimal) > 0) {
        List<Map> history = state.cycleHistory as List<Map>
        String tankInfo = ""
        if (history?.size() >= 2) {
            String tu = deriveTankUsage(history[0] as Map, history[1] as Map)
            if (tu != "—") tankInfo = " (tank: ${tu})"
        }
        status.append("<br/><b>Last Pump Run:</b> ${fmtDec(state.lastRunDuration)}s, coincident flow ${fmtVol(state.lastRunCoincidentFlow)}L @ ${fmtDec(state.lastRunCoincidentLpm)} LPM${tankInfo}<br/>")
    }

    // Last flow event details
    if (enableFlowTracking && state.lastFlowVolume && (state.lastFlowVolume as BigDecimal) > 0) {
        status.append("<b>Last Flow:</b> ${fmtVol(state.lastFlowVolume)}L in ${fmtDec(state.lastFlowDuration)}s<br/>")
    }

    // Statistics
    if (state.pumpTimeMax && (state.pumpTimeMax as long) > 0) {
        status.append("<br/><b>Statistics:</b><br/>")
        status.append("Longest: ${fmtDec((state.pumpTimeMax as long) / 1000.0)}s (${state.pumpTimeMaxDate})<br/>")
        status.append("Shortest: ${fmtDec((state.pumpTimeMin as long) / 1000.0)}s (${state.pumpTimeMinDate})<br/>")
        if (state.totalFlowVolume) {
            status.append("Total consumption: ${fmtVol(state.totalFlowVolume)}L<br/>")
        }
        if (state.totalTankUsage && (state.totalTankUsage as BigDecimal) > 0) {
            status.append("Total tank usage: ${fmtVol(state.totalTankUsage)}L<br/>")
        }
        if (state.totalCoincidentFlow && (state.totalCoincidentFlow as BigDecimal) > 0) {
            status.append("<small>Total coincident flow (during pump cycles): ${fmtVol(state.totalCoincidentFlow)}L</small><br/>")
        }
    }

    // Device info
    if (pumpSwitch) {
        Object rawPower = pumpSwitch.currentValue("power")
        String powerLabel = rawPower != null ? "${rawPower as BigDecimal}W" : "—"
        status.append("<br/><small>Pump: ${esc(pumpSwitch.displayName)} (${powerLabel})</small><br/>")
    }
    if (waterMeter) {
        Object currentVolume = waterMeter.currentValue(waterMeterAttribute ?: "volume")
        status.append("<small>Meter: ${esc(waterMeter.displayName)} (${esc(currentVolume)}L)</small><br/>")
    }

    return status.toString()
}

// ==================== Device Helpers ====================

private List<String> getDeviceAttributes(DeviceWrapper device) {
    if (!device) return []
    List<String> attributes = device.getSupportedAttributes().collect { it.name }
    return attributes.unique().sort() ?: ["No supported attributes found"]
}

// ==================== Notifications ====================

private void sendNotification(String message) {
    if (notificationDevices) {
        notificationDevices.each { device ->
            device.deviceNotification(message)
        }
        logInfo("Notification sent: ${message}")
    } else {
        logWarn("No notification device configured. Message: ${message}")
    }
}

// ==================== Utilities ====================

// HTML-escapes text for paragraph content and single-quoted attributes.
@CompileStatic
static String esc(Object s) { s == null ? '' : s.toString().replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace("'", '&#39;') }

/**
 * Derive tank usage (between-cycle consumption) from adjacent history entries.
 * History is newest-first, so prevEntry is the chronologically earlier cycle.
 * Returns formatted string or "—" if not computable.
 */
private String deriveTankUsage(Map currentEntry, Map prevEntry) {
    if (prevEntry == null || currentEntry.volumeAtStart == null || prevEntry.volumeAtEnd == null) {
        return "—"
    }
    BigDecimal gap = (currentEntry.volumeAtStart as BigDecimal) - (prevEntry.volumeAtEnd as BigDecimal)
    return gap >= 0 ? "${fmtVol(gap)}L" : "—"
}

private String formatDate(long timestamp) {
    return new Date(timestamp).format("yyyy-MM-dd HH:mm:ss", location.timeZone)
}

@CompileStatic
private String fmtVol(Number value) {
    return ((value ?: 0) as BigDecimal).setScale(1, BigDecimal.ROUND_HALF_UP).toString()
}

@CompileStatic
private String fmtDec(Number value) {
    return ((value ?: 0) as BigDecimal).setScale(1, BigDecimal.ROUND_HALF_UP).toString()
}

void logsOff() {
    checkVersion()
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

// ── Logging (app) ─────────────────────────────────────────────────────
//   ⬇️ Evt  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${app.getLabel()}: " }

void logEvt  (String m) { if (debugEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${app.getLabel()}: ${m}" }
void logDebug(String m) { if (debugEnable) log.debug "${app.getLabel()}: ${m}" }
