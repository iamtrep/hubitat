// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 Fridge Monitor

 Models one refrigerator or freezer from its smart plug's power readings, plus optional door
 contacts and a temperature sensor, as a state machine: compressor starts that work or trip, runs,
 defrosts, the door. Sends its own alerts (door ajar, long run, warm and not cooling, ...) and keeps the evidence of
 aging (failed-start share, quick restarts, duty cycle) on a "Fridge State" device.
*/

import groovy.transform.CompileStatic
import groovy.transform.Field
import java.nio.file.AccessDeniedException

@Field static final String CODE_VERSION = "0.3.0"

definition(
    name: "Fridge Monitor",
    namespace: "iamtrep",
    author: "pj",
    description: "A fridge's compressor starts, runs, defrosts and door from its plug's power and door contacts, with alerts",
    menu: "Automations", // new in platform 2.5.0
    category: "Convenience",
    // Power and temperature readings, contact and switch events and the app's timers all read and write the same
    // episode state (the open attempt, run, defrost and door timers). The plug reports at most
    // every 10 s and each handler is short, so one at a time costs nothing.
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/apps/FridgeMonitor/FridgeMonitor.groovy",
    documentationLink: "https://github.com/iamtrep/hubitat/tree/main/apps/FridgeMonitor",
    iconUrl: "", iconX2Url: ""
)

@Field static final Map ALERTS = [
    doorAjar   : [title: 'Door ajar', on: true],
    longRun    : [title: 'Long run', on: true],
    warmNotCooling: [title: 'Warm and not cooling', on: true],
    notCooling : [title: 'Not cooling', on: true],
    stalled    : [title: 'Stalled after a trip', on: true],
    burst      : [title: 'Failed starts in a row', on: true],
    relayTrip  : [title: 'Relay switched itself off', on: true],
    defrostLong: [title: 'Defrost too long', on: true],
    noDefrost  : [title: 'No defrost', on: false],
    plugSilent : [title: 'Plug silent', on: true]]
@Field static final String CSV_HEADER = "date,good,failed,quick,quick_failed,relay_trips,defrosts,duty_pct,run_median_min,run_p90_min,run_p99_min,recovery_max_min,defrost_max_min,door_opens,door_open_min,door_light_only\n"
@Field static final long DAY_MS = 86400000L

preferences {
    page(name: "mainPage")
}

// ── UI ────────────────────────────────────────────────────────────────

String esc(Object s) { s == null ? '' : s.toString().replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace("'", '&#39;') }

Map mainPage() {
    List<String> errs = validate()
    dynamicPage(name: "mainPage", title: "", install: errs.isEmpty(), uninstall: true) {
        section {
            label title: "App name", required: false
            if (errs) paragraph "<div class='p-message p-message-error p-3 border-round'>${errs.collect { esc(it) }.join('<br>')}</div>"
            if (state.fridge != null) paragraph rawHtml: true, statusHtml()
        }
        section("Devices") {
            input "plug", "capability.powerMeter", title: "The fridge's plug (power meter)", required: true
            input "contacts", "capability.contactSensor", title: "Door contacts (optional)", multiple: true, required: false
            input "tempSensor", "capability.temperatureMeasurement", title: "Temperature sensor in the fridge (optional)", required: false, submitOnChange: true
            input "notifyDevices", "capability.notification", title: "Notification devices", multiple: true, required: false
            input "notifyOn", "bool", title: "Send notifications (off: alerts only go on the device's alert attribute)", defaultValue: true
        }
        section("Power levels (W)", hideable: true, hidden: state.fridge != null) {
            paragraph "Defaults are one 1992 fridge's. See the README for calibrating from history."
            input "surgeFloor", "decimal", title: "Start surge: readings from", defaultValue: 700, required: true, width: 4
            input "runLo", "decimal", title: "Compressor running: from", defaultValue: 100, required: true, width: 4
            input "defrostLo", "decimal", title: "Defrost heater: from", defaultValue: 450, required: true, width: 4
            input "lightLo", "decimal", title: "Light (compressor off): from", defaultValue: 25, required: true, width: 4
            input "lightHi", "decimal", title: "Light: up to", defaultValue: 90, required: true, width: 4
            input "stepLo", "decimal", title: "The light during a run: a rise from", defaultValue: 30, required: true, width: 4
            input "stepHi", "decimal", title: "The light during a run: up to", defaultValue: 50, required: true, width: 4
            input "tripOn", "bool", title: "Idle after an overload trip reads its own level", defaultValue: true, submitOnChange: true, width: 4
            if (tripOn != false) {
                input "tripLo", "decimal", title: "Trip level: from", defaultValue: 5, required: true, width: 4
                input "tripHi", "decimal", title: "Trip level: up to", defaultValue: 20, required: true, width: 4
            }
        }
        section("Alerts", hideable: true, hidden: state.fridge != null) {
            ALERTS.each { String k, Map a -> input "alert_${k}", "bool", title: a.title, defaultValue: a.on, width: 4 }
            input "ajarMinutes", "number", title: "Door ajar after (min)", defaultValue: 3, range: "1..120", required: true, width: 4
            input "ajarRepeatMinutes", "number", title: "Repeat door ajar every (min, 0: once)", defaultValue: 10, range: "0..240", required: true, width: 4
            input "longRunMinutes", "number", title: "Long run: at least (min; raised to 1.5 × the 28-day p99)", defaultValue: 120, range: "10..1440", required: true, width: 4
            if (tempSensor) input "warmLimit", "decimal", title: "Warm: above (${tempUnit()})", defaultValue: warmDefaults().limit, required: true, width: 4
            input "notCoolingMinutes", "number", title: "Not cooling after (min)", defaultValue: 180, range: "10..1440", required: true, width: 4
            input "stallMinutes", "number", title: "Stalled after a trip (min)", defaultValue: 20, range: "1..240", required: true, width: 4
            input "burstCount", "number", title: "Failed starts in a row", defaultValue: 3, range: "2..20", required: true, width: 4
            input "defrostLongMinutes", "number", title: "Defrost too long after (min)", defaultValue: 15, range: "1..120", required: true, width: 4
            input "noDefrostHours", "number", title: "No defrost for (h)", defaultValue: 36, range: "1..240", required: true, width: 4
        }
        section("Logging", hideable: true, hidden: true) {
            input "txtEnable", "bool", title: "Enable info logging", defaultValue: true
            input "debugEnable", "bool", title: "Enable debug logging (turns off after 30 minutes)", defaultValue: false, submitOnChange: true
            if (debugEnable) input "traceEnable", "bool", title: "Enable trace logging (turns off with debug)", defaultValue: false
        }
    }
}

String statusHtml() {
    Map st = state.fridge as Map
    Map day = state.day as Map
    StringBuilder h = new StringBuilder("<p><b>${esc(st.fs ?: 'not known yet')}</b>, door ${esc(st.door)}")
    if (st.reportAt) h << " · last reading ${((now() - (st.reportAt as long)).intdiv(1000L))} s ago"
    if (tempSensor && st.tempV != null) h << " · ${st.tempV} ${tempUnit()}${st.warm ? ', warm' : ''}"
    List active = (st.alerts as Map).keySet().findAll { alertOn(it as String) }.toList()
    if (active) h << " · <b>alert: ${esc(active.collect { ALERTS[it]?.title ?: it }.join(', '))}</b>"
    h << "</p>"
    if (day) h << "<p>Today: ${day.good} good starts, ${day.failed} failed, ${day.quick} quick restarts, ${day.defrosts} defrosts, ${day.doorOpens ?: 0} door openings (${day.doorLight ?: 0} by the light alone)</p>"
    BigDecimal lvl = runLevel(st)
    h << "<p>Run level (95th percentile, 75 s into a run): ${lvl == null ? "learning, ${((st.runLevels ?: []) as List).size()} of 10 runs" : "${lvl} W"}</p>"
    Map w = core28()
    if (w.attempts) h << "<p>Last ${w.days} days: failed share ${w.failedShare} % (95 %: ${w.failedCi?.join('–')} %), quick restarts ${w.quickShare} % of ${w.attempts} attempts, ${w.relayTrips} relay trips</p>"
    return h.toString()
}

List<String> validate() {
    List<String> errs = []
    if (!plug) errs << 'Choose the plug'
    Map c = currentCfg()
    List<BigDecimal> edges = [c.tripLo, c.tripHi, c.lightLo, c.lightHi, c.runLo, c.defrostLo, c.surgeFloor].findAll { it != null } as List<BigDecimal>
    if (edges.any { it == null }) errs << 'Every level needs a value'
    else for (int i = 1; i < edges.size(); i++) if (edges[i] <= edges[i - 1]) { errs << 'The levels must rise: trip, light, running, defrost, surge'; break }
    if (c.stepLo == null || c.stepHi == null || c.stepLo <= 10G || c.stepHi <= c.stepLo) errs << 'The light during a run: the rise must be over 10 W, and the upper limit above it'
    return errs
}

// ── Lifecycle ─────────────────────────────────────────────────────────

void installed() { checkVersion(false); initialize() }

void updated() { checkVersion(false); unsubscribe(); unschedule(); initialize() }

void uninstalled() { if (getChildDevice(dni())) deleteChildDevice(dni()) }

void initialize() {
    stateDevice()
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
    if (validate()) { logWarn "settings incomplete: ${validate().join('; ')}"; return }
    List ids = (contacts ?: []).collect { it.id.toString() }
    boolean fresh = state.fridge == null
    if (fresh) state.fridge = newFridge(ids)
    Map doors = [:]
    (contacts ?: []).each { doors[it.id.toString()] = (it.currentValue("contact") ?: 'closed') }
    (state.fridge as Map).doors = doors
    if (state.day == null) state.day = newDay(now())
    if (state.ring == null) state.ring = []
    Map fold = foldEarlyRow(state.ring as List, state.day as Map, location.timeZone)
    if (fold.folded) {
        state.ring = fold.ring
        state.day = fold.day
        logWarn "a day closed twice in one night: its last row is back in the open day"
    }
    // Another sensor, or none: the old one's readings and warm episode say nothing any more.
    String tempId = tempSensor?.id?.toString()
    if (state.tempId != tempId) { resetTemp(state.fridge as Map); state.tempId = tempId }
    if (fresh) seedFromPlug()
    seedFromSensor()
    subscribe(plug, "power", "powerHandler", [filterEvents: false])
    if (plug.hasCapability("Switch")) subscribe(plug, "switch", "switchHandler")
    if (contacts) subscribe(contacts, "contact", "contactHandler")
    // Every report counts, a repeated value too: it shows the sensor is alive.
    if (tempSensor) subscribe(tempSensor, "temperature", "tempHandler", [filterEvents: false])
    subscribe(location, "systemStart", "systemStartHandler")
    // Fixed per instance, so saving the app keeps the time; spread between 00:05 and 00:54.
    long n = app.id as long
    schedule("${n % 60} ${5 + (n * 7) % 50} 0 ? * *", "rollDay")
    schedule("${(n * 13) % 60} */5 * ? * *", "wakeHandler")   // watchdog: a lost runInMillis is re-run
    run([type: 'tick'], "settings saved")
}

// The plug's current reading counts from the time it was reported. It goes through run() like
// any reading, so the first state reaches the device.
void seedFromPlug() {
    def s = plug.currentState("power")
    if (s?.value != null && s?.date != null) run([type: 'power', v: s.value, t: s.date.time as long], "the plug's current reading")
}

// The same for the temperature, when it is newer than the last one taken.
void seedFromSensor() {
    def s = tempSensor?.currentState("temperature")
    if (s?.value == null || s?.date == null) return
    long t = s.date.time as long
    if (t > (((state.fridge as Map).tempAt ?: 0L) as long)) run([type: 'temp', v: s.value, t: t], "the sensor's current reading")
}

void systemStartHandler(evt) {
    checkVersion()
    // Readings during the restart were lost: an open run or defrost is dropped unrecorded.
    resetAfterGap(state.fridge as Map)
    seedFromPlug()
    seedFromSensor()
    run([type: 'tick'], "hub restart")
}

void logsOff() {
    checkVersion()
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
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

// ── Configuration ─────────────────────────────────────────────────────

Map currentCfg() {
    boolean trip = settings.tripOn != false
    Map w = core28()
    long longRun = ((settings.longRunMinutes ?: 120) as long) * 60000L
    if (w.runP99 != null) longRun = Math.max(longRun, ((w.runP99 as BigDecimal) * 1.5G * 60000G).longValue())
    return [surgeFloor: dec(settings.surgeFloor, 700), tripLo: trip ? dec(settings.tripLo, 5) : null, tripHi: trip ? dec(settings.tripHi, 20) : null,
            lightLo: dec(settings.lightLo, 25), lightHi: dec(settings.lightHi, 90), runLo: dec(settings.runLo, 100), defrostLo: dec(settings.defrostLo, 450),
            settleMs: 20000L, defrostSettleMs: 120000L, tripWindowMs: 30000L, refreshWaitMs: 30000L, lightCheckMs: 10000L, silentMs: 75 * 60000L,
            ajarMs: mins(settings.ajarMinutes, 3), ajarRepeatMs: mins(settings.ajarRepeatMinutes, 10), longRunMs: longRun,
            stallMs: mins(settings.stallMinutes, 20), burstCount: (settings.burstCount ?: 3) as int,
            notCoolingMs: mins(settings.notCoolingMinutes, 180), defrostLongMs: mins(settings.defrostLongMinutes, 15),
            noDefrostMs: alertOn('noDefrost') ? mins(settings.noDefrostHours, 36) * 60L : null,
            hasContacts: contacts as boolean, quickMs: 120000L,
            stepLo: dec(settings.stepLo, 30), stepHi: dec(settings.stepHi, 50), rampMs: 30000L, startCheckMs: 75000L,
            lightMarginW: 15G, pendMs: 120000L] + warmCfg()
}

// The warm-and-not-cooling settings, in the hub's temperature unit.
Map warmCfg() {
    if (!tempSensor) return [:]
    Map d = warmDefaults()
    return [warmLimit: dec(settings.warmLimit, d.limit), warmFall: d.fall, warmClear: d.clear,
            warmGraceMs: 30 * 60000L, warmWindowMs: 90 * 60000L, warmAvgMs: 15 * 60000L, tempUnit: tempUnit(), tempHolds: alertOn('warmNotCooling')]
}

Map warmDefaults() { location.temperatureScale == 'F' ? [limit: 43G, fall: 1.35G, clear: 0.9G] : [limit: 6G, fall: 0.75G, clear: 0.5G] }

String tempUnit() { "°${location.temperatureScale}" }

BigDecimal dec(Object v, Number d) { numOrNull(v) ?: new BigDecimal(d.toString()) }

long mins(Object v, long d) { ((v == null ? d : v) as long) * 60000L }

boolean alertOn(String name) { settings["alert_${name}".toString()] == null ? (ALERTS[name]?.on != false) : settings["alert_${name}".toString()] as boolean }

Map core28() { window28((state.ring ?: []) as List<Map>) }

// ── Inputs ────────────────────────────────────────────────────────────

void powerHandler(evt) {
    checkVersion()
    logEvt "${evt.value} W"
    run([type: 'power', v: evt.value, t: evt.date.time as long], "reading")
}

void tempHandler(evt) {
    checkVersion()
    logEvt "${evt.displayName} ${evt.value} ${tempUnit()}"
    run([type: 'temp', v: evt.value, t: evt.date.time as long], "temperature")
}

void switchHandler(evt) {
    checkVersion()
    logEvt "switch ${evt.value} (${evt.type})"
    // The plug's driver marks the report after a hub command digital; anything else is physical.
    run([type: 'switch', value: evt.value, t: evt.date.time as long, commanded: evt.type == 'digital'], "switch")
}

void contactHandler(evt) {
    checkVersion()
    logEvt "${evt.displayName} ${evt.value}"
    run([type: 'contact', door: evt.deviceId.toString(), value: evt.value, t: evt.date.time as long], "contact")
}

void wakeHandler() {
    checkVersion()
    run([type: 'tick'], "timer")
    // A close missed (the hub was off, or saving the app moved it past the night's time) runs
    // once the night's window has passed.
    long t = now()
    if (dayDue(state.day as Map, t, location.timeZone) && t - localMidnight(t, location.timeZone) >= 60L * 60000L) rollDay()
}

// ── Evaluation ────────────────────────────────────────────────────────

void run(Map input, String why) {
    if (validate()) return
    Map cfg = currentCfg()
    Map r = stepFridge(state.fridge as Map, input, cfg, now())
    state.fridge = r.st
    tally(state.day as Map, r.fx as List<Map>, cfg.quickMs as long)
    apply(r.fx as List<Map>, why)
    if (r.wakeAt != null) runInMillis(Math.max(1L, (r.wakeAt as long) - now()), "wakeHandler", [misfire: "ignore"])
}

void apply(List<Map> fx, String why) {
    Map attrs = [:]
    fx.each { Map e ->
        switch (e.e) {
            case 'attr':
                attrs[e.name] = e.value
                if (e.name == 'fridgeState') logInfo "${e.value} (${why})"
                break
            case 'good':
                if (e.offMs != null) attrs.lastOffMinutes = ((e.offMs as long) / 60000.0G).setScale(1, BigDecimal.ROUND_HALF_UP)
                recordStart(e.t as long, false)
                break
            case 'fail':
                if (e.offMs != null) attrs.lastOffMinutes = ((e.offMs as long) / 60000.0G).setScale(1, BigDecimal.ROUND_HALF_UP)
                recordStart(e.t as long, true)
                logInfo "failed start${e.relay ? ' (the relay cut it)' : ''}"
                break
            case 'runEnd':
                attrs.lastRunMinutes = (((e.end as long) - (e.start as long)) / 60000.0G).setScale(1, BigDecimal.ROUND_HALF_UP)
                recordRun(e.start as long, e.end as long)
                break
            case 'defrostEnd':
                attrs.lastDefrost = e.end
                break
            case 'relay':
                logInfo "plug switch ${e.value}"
                break
            case 'longHeld':
                logInfo "compressor running for ${e.minutes} min; no long-run alert while the temperature is in range or falling"
                break
            case 'opening':
                logDebug "door opening ${new Date(e.start as long).format('HH:mm:ss', location.timeZone)}, ${(((e.end as long) - (e.start as long)) / 1000).intValue()} s${e.light ? ', by the light' : ''}"
                break
            case 'refresh':
                logInfo "the light has shown for the door-ajar limit with every door closed: asking ${plug.displayName} for a reading"
                if (plug.hasCommand("refresh")) plug.refresh()
                else logInfo "${plug.displayName} has no refresh command: the plug's next report decides, else the no-answer alert follows"
                break
            case 'alert':
                if (!alertOn(e.name as String)) break
                String title = ALERTS[e.name]?.title ?: e.name
                String msg = "${e.on ? title : title + ' cleared'}: ${e.text}"
                if (e.on) logWarn msg else logInfo msg
                if (settings.notifyOn != false) notify("${app.getLabel()}: ${msg}")
                break
        }
    }
    attrs.putAll(windowAttrs())
    List active = ((state.fridge as Map).alerts as Map).keySet().findAll { alertOn(it as String) }.toList().sort()
    attrs.alert = active ? active.join(',') : 'none'
    stateDevice().updateStatus(attrs)
}

void notify(String msg) {
    if (!notifyDevices) { logWarn "no notification device: ${msg}"; return }
    notifyDevices.each { it.deviceNotification(msg) }
}

// The last 24 h of start attempts and run time, for the rolling attributes.
void recordStart(long t, boolean failed) {
    List rs = (state.recentStarts ?: []) as List
    rs << [t, failed]
    state.recentStarts = rs.findAll { (it[0] as long) > now() - DAY_MS }
}

void recordRun(long start, long end) {
    List rr = (state.recentRuns ?: []) as List
    rr << [start, end]
    state.recentRuns = rr.findAll { (it[1] as long) > now() - DAY_MS }
}

Map windowAttrs() {
    long from = now() - DAY_MS
    List rs = ((state.recentStarts ?: []) as List).findAll { (it[0] as long) > from }
    long runMs = ((state.recentRuns ?: []) as List).sum { Math.min(it[1] as long, now()) - Math.max(it[0] as long, from) } ?: 0L
    Map w = core28()
    List rows = (state.ring ?: []) as List
    List last7 = rows.size() > 7 ? rows[-7..-1] : rows
    Map m = [startAttempts24h: rs.size(), failedStarts24h: rs.count { it[1] },
             dutyCycle24h: (runMs * 100.0G / DAY_MS).setScale(1, BigDecimal.ROUND_HALF_UP)]
    if (w.failedShare != null) m.failedStartShare28d = w.failedShare
    if (w.quickShare != null) m.quickRestartShare28d = w.quickShare
    List lastRows30 = rows.size() > 30 ? rows[-30..-1] : rows
    m.relayTrips30d = lastRows30.sum { it.relayTrips as int } ?: 0
    List duties = last7.collect { it.duty }.findAll { it != null }
    if (duties) m.dutyCycle7d = (duties.sum() / duties.size()).setScale(1, BigDecimal.ROUND_HALF_UP)
    return m
}

// ── Daily roll-up ─────────────────────────────────────────────────────

void rollDay() {
    checkVersion()
    long t = now()
    if (!dayDue(state.day as Map, t, location.timeZone)) return   // already closed tonight
    Map row = dayRow(state.day as Map, t)
    List ring = ((state.ring ?: []) as List) + [row]
    state.ring = ring.size() > 35 ? ring[-35..-1] : ring
    state.day = newDay(t)
    String date = dayLabel(t, location.timeZone)
    String line = [date, row.good, row.failed, row.quick, row.quickFailed, row.relayTrips, row.defrosts, row.duty,
                   row.runMedian, row.runP90, row.runP99, row.recoveryMax, row.defrostMin, row.doorOpens, row.doorOpenMin,
                   row.doorLight].collect { it == null ? '' : it }.join(',') + "\n"
    appendCsvRow("fridge-${app.id}.csv", CSV_HEADER, line)
    logInfo "day closed: ${row.good} good starts, ${row.failed} failed, duty ${row.duty} %"
    stateDevice().updateStatus(windowAttrs())
}

// ── File Manager ──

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

// ── State device ──────────────────────────────────────────────────────

String dni() { "fridge-${app.id}" }

String deviceLabel() { app.getLabel() == "Fridge Monitor" ? "Fridge State" : "${app.getLabel()} State" }

def stateDevice() {
    def d = getChildDevice(dni())
    if (!d) {
        d = addChildDevice("iamtrep", "Fridge State", dni(), [name: "Fridge State", label: deviceLabel(), isComponent: true])
        logCfg "created ${d.displayName}"
    }
    return d
}

// ── Core (pure) ───────────────────────────────────────────────────────
// Self-contained: arguments in, values out. No settings, state, devices or logs.
// tests/test_core.groovy parses and runs this block off-hub.
//
// Bands. A reading at or above surgeFloor is a surge; below it, its band comes from the
// power-levels block's classify() over the fridge's band starts. 'gap' bands are levels no
// state uses; a reading held there for unknownMs makes the state unknown.

// The band list classify() reads, in ascending order of where each band starts.
List<Map> bandList(Map cfg) {
    List<Map> b = [[name: 'idle', from: 0G]]
    if (cfg.tripLo != null) {
        b << [name: 'trip', from: cfg.tripLo as BigDecimal]
        b << [name: 'gap1', from: cfg.tripHi as BigDecimal]
    }
    b << [name: 'light', from: cfg.lightLo as BigDecimal]
    b << [name: 'gap2', from: cfg.lightHi as BigDecimal]
    b << [name: 'run', from: cfg.runLo as BigDecimal]
    b << [name: 'defrost', from: cfg.defrostLo as BigDecimal]
    return b
}

String bandOf(BigDecimal w, Map cfg) {
    if (w >= (cfg.surgeFloor as BigDecimal)) return 'surge'
    return classify(w, bandList(cfg), null, 0G, null)
}

// A fresh state for stepFridge.
Map newFridge(List doorIds = []) {
    Map doors = [:]
    doorIds.each { doors[it.toString()] = 'closed' }
    return [span: null, reportAt: null, att: null, runGood: false, defrostOn: false,
            trippedAt: null, lastStop: null, attemptAt: null, recoveryNext: false,
            fs: null, sw: 'on', doors: doors, contactOpenAt: null, contactOpenOk: null,
            lightOn: false, door: 'closed', refreshAt: null, ajar: false, ajarNext: null,
            ajarWhy: null, alerts: [:], lightOk: true, contactOk: true,
            lastV: null, lightAt: null, lightStep: false, lightHeld: false, lightLevel: null, lightBase: null, lightCheckAt: null, lightCheckFrom: null,
            lightOffAt: null, runLevels: [], levelSpan: null, runSpanEnd: null, openAt: null, openContact: false,
            openStep: false, openRamp: false, pend: [], tempV: null, tempAt: null, warm: null, longHeld: null]
}

// One input into the fridge model. input.type is 'power' [v, t], 'temp' [v, t], 'contact' [door, value, t],
// 'switch' [value, t, commanded] or 'tick' [t]. Returns [st: Map, fx: List<Map>, wakeAt: Long].
// Effects (fx), each a Map with key e:
//   attr     [name, value]                    an attribute changed
//   good     [t, offMs]                       a good start; t is the run's first reading
//   fail     [t, offMs, relay]                a failed start; t is the attempt's first surge
//   runEnd   [start, end, recovery]           a good start's run ended
//   defrost  [start] / defrostEnd [start, end]
//   relay    [value, t]
//   alert    [name, on, t, repeat, text]       raised, repeated or cleared
//   refresh  [t]                              ask the plug for a reading
//   longHeld [t, minutes]                     a run past the long-run limit, held back by the temperature
//   opening  [start, end, light]              a door opening ended; light: seen by the light alone
Map stepFridge(Map st, Map input, Map cfg, long now) {
    List<Map> fx = []
    String type = input.type
    if (type == 'power') onPower(st, numOrNull(input.v), input.t as long, cfg, fx)
    else if (type == 'temp') onTemp(st, numOrNull(input.v), input.t as long, cfg, fx)
    else if (type == 'contact') onContact(st, input.door.toString(), input.value as String, input.t as long, cfg, fx)
    else if (type == 'switch') onSwitch(st, input.value as String, input.t as long, input.commanded == true, fx)
    evalTime(st, cfg, now, fx)
    publish(st, cfg, now, fx)
    return [st: st, fx: fx, wakeAt: nextWake(st, cfg, now)]
}

void onPower(Map st, BigDecimal v, long t, Map cfg, List<Map> fx) {
    if (v == null) return
    BigDecimal prev = numOrNull(st.lastV)
    st.lastV = v
    st.reportAt = t
    if (st.firstReportAt == null) st.firstReportAt = t
    clearAlert(st, 'plugSilent', t, fx)
    String band = bandOf(v, cfg)
    Map sp = st.span as Map
    if (sp == null || sp.band != band) {
        if (sp != null) closeSpan(st, sp, t, cfg, fx)
        st.span = [band: band, t: t]
        if ((band == 'run' || band == 'surge') && st.attemptAt == null) st.attemptAt = t
        // A light that came on from idle less than the settle time before a start was the start's
        // own ramp reading: it ends at the start and its opening is not counted.
        if (st.lightOn && (band == 'run' || band == 'surge') && st.lightLevel == null && st.lightCheckFrom == null
                && !st.lightStep && st.lightAt != null && t - (st.lightAt as long) < (cfg.settleMs as long)) {
            st.openRamp = true
            lightOff(st, t, fx)
        }
        if (st.lightOn && (band == 'run' || band == 'surge') && st.lightLevel == null && st.lightCheckFrom == null) st.lightCheckFrom = t
        if (st.lightOn && band == 'run' && st.lightLevel == null) st.lightCheckAt = t + (cfg.startCheckMs as long)
        if (band == 'light') { st.lightCheckAt = null; st.lightCheckFrom = null; st.lightLevel = null; st.lightBase = null }
    }
    followLight(st, v, prev, band, t, cfg, fx)
    // A refresh the app asked for is answered by the first report after it: the light read again
    // (alone, or as the run level it set) raises door ajar. A start ramp can't show the light;
    // the start check decides then.
    if (st.refreshAt != null && t >= (st.refreshAt as long)) {
        st.refreshAt = null
        if (st.lightOn && (band == 'light' || (band == 'run' && st.lightLevel != null))) {
            raiseAjar(st, cfg, t, 'light', fx)
            if (cfg.hasContacts && !anyContactOpen(st) && st.contactOk) { st.contactOk = false }
        }
    }
    if (band == 'surge') {
        if (st.att == null) st.att = [start: t, lastSurge: t, relayOff: false]
        else (st.att as Map).lastSurge = t
    } else if (band == 'trip' && st.att != null && t - ((st.att as Map).lastSurge as long) <= (cfg.tripWindowMs as long)) {
        failStart(st, t, false, cfg, fx)
    }
}

// ── Warm and not cooling ──
// A warm episode (st.warm) starts at a reading above warmLimit and ends at one warmClear or more
// under it, so a fridge that hovers at the limit stays in one episode. Its first warmGraceMs are
// for warming up, after a load for example. From then on, the temperature must be warmFall or
// more below what it was warmWindowMs before, each an average over warmAvgMs: a sensor's readings
// jump by a few tenths, and two single ones can look level in a fridge that cools. A defrost warms the fridge, so the wait starts
// again at its end. warm.from is where the wait starts, null when a restart hid a defrost's end;
// warm.temps holds the readings the window can still reach.
void onTemp(Map st, BigDecimal v, long t, Map cfg, List<Map> fx) {
    if (v == null || cfg.warmLimit == null) return
    st.tempV = v
    st.tempAt = t
    BigDecimal limit = cfg.warmLimit as BigDecimal
    if (st.warm == null) {
        if (v > limit) st.warm = [at: t, from: t, temps: [[t, v]]]
    } else if (v <= limit - (cfg.warmClear as BigDecimal)) {
        st.warm = null
        clearAlert(st, 'warmNotCooling', t, fx)
    } else {
        Map w = st.warm as Map
        List<List> l = (w.temps as List<List>) + [[t, v]]
        // The last reading at or before the oldest time averaged still stands there; older ones do not count.
        int i = l.findLastIndexOf { (it[0] as long) <= t - (cfg.warmWindowMs as long) - (cfg.warmAvgMs as long) }
        w.temps = i > 0 ? l.drop(i) : l
    }
}

// The sensor has reported lately, so its last reading can be judged.
boolean tempLive(Map st, Map cfg, long now) {
    return cfg.warmLimit != null && st.tempAt != null && now - (st.tempAt as long) < (cfg.silentMs as long)
}

void evalWarm(Map st, Map cfg, long now, List<Map> fx) {
    Map w = st.warm as Map
    if (w == null || cfg.warmLimit == null) return
    if (w.from == null) w.from = now
    if (!warmJudged(st) || !tempLive(st, cfg, now) || now < warmFirstCheck(w, cfg)) return
    BigDecimal before = avgTemp(w, now - (cfg.warmWindowMs as long), cfg.warmAvgMs as long)
    BigDecimal v = avgTemp(w, now, cfg.warmAvgMs as long)
    if (before - v >= (cfg.warmFall as BigDecimal)) return
    Closure show = { BigDecimal x -> "${x.setScale(1, BigDecimal.ROUND_HALF_UP)} ${cfg.tempUnit}" }
    raiseAlert(st, 'warmNotCooling', now, "compressor ${st.runGood ? 'running' : 'off'}, ${show(v)} now, ${show(before)} ${(cfg.warmWindowMs as long).intdiv(60000L)} min ago".toString(), fx)
}

// The mean temperature over the span ms up to end, each reading standing until the next.
BigDecimal avgTemp(Map w, long end, long span) {
    List<List> l = w.temps as List<List>
    BigDecimal sum = 0G
    for (int i = 0; i < l.size(); i++) {
        long from = i == 0 ? end - span : Math.max(end - span, l[i][0] as long)
        long to = i + 1 < l.size() ? Math.min(end, l[i + 1][0] as long) : end
        if (to > from) sum += numOrNull(l[i][1]) * (to - from)
    }
    return sum / span
}

// Whether the episode is open to the check: not during a defrost, and not once it has alerted.
boolean warmJudged(Map st) {
    return st.warm != null && (st.span as Map)?.band != 'defrost' && !(st.alerts as Map).warmNotCooling
}

long warmFirstCheck(Map w, Map cfg) { (w.from as long) + (cfg.warmGraceMs as long) + (cfg.warmWindowMs as long) }

// Forget the temperature: the sensor was changed or removed.
Map resetTemp(Map st) {
    st.tempV = null; st.tempAt = null; st.warm = null
    (st.alerts as Map).remove('warmNotCooling')
    return st
}

// The span that ends at t, when a reading in another band arrives.
void closeSpan(Map st, Map sp, long t, Map cfg, List<Map> fx) {
    String band = sp.band
    long start = sp.t as long
    if (band == 'run' && st.runGood) {
        fx << [e: 'runEnd', start: start, end: t, recovery: st.recoveryNext == true]
        st.recoveryNext = false
        st.runGood = false
        st.lastStop = t
        st.runStart = null
        clearAlert(st, 'longRun', t, fx)
    } else if (band == 'run' && st.att == null) {
        // A run too short to be a start, with no surge: an inrush or a step between levels.
        st.attemptAt = null
    }
    if (band == 'defrost' && st.defrostOn) {
        fx << [e: 'defrostEnd', start: start, end: t]
        st.defrostOn = false
        st.recoveryNext = true
        st.lastDefrostEnd = t
        if (st.warm != null) (st.warm as Map).from = t
        clearAlert(st, 'defrostLong', t, fx)
    }
    if (band == 'run') {
        st.runSpanEnd = t
        // A light seen only as a step that ended shortly before the run did: the compressor's own
        // reading before it stops, not a door. It is not counted.
        st.pend = ((st.pend ?: []) as List<Map>).findAll { t - (it.end as long) >= (cfg.pendMs as long) }
    }
}

// The light, from a reading. It goes off below the light band, and in a run on a drop from the
// level it set. During a settled run (past its start ramp), a rise of a light's size is the light
// coming on over the compressor. Through a start ramp and a defrost the light stays as it was:
// those readings can't show it, and the start check decides.
void followLight(Map st, BigDecimal v, BigDecimal prev, String band, long t, Map cfg, List<Map> fx) {
    boolean below = band == 'idle' || band == 'trip' || band == 'gap1'
    if (st.lightHeld) {
        BigDecimal off = (cfg.stepLo as BigDecimal) - 10G
        if (band != 'run' || (st.lightLevel as BigDecimal) - v >= off || v - (st.lightBase as BigDecimal) < off) {
            st.lightHeld = false; st.lightLevel = null; st.lightBase = null; st.lightAt = null
        } else st.lightLevel = v
        return
    }
    if (st.lightOn) {
        if (below) { lightOff(st, t, fx); return }
        if (band == 'run' && st.lightLevel != null) {
            // Off on a single drop of the light's size, or once the reading is back near the level
            // under the light (some rises fade out in steps of the plug's reporting delta).
            BigDecimal off = (cfg.stepLo as BigDecimal) - 10G
            if ((st.lightLevel as BigDecimal) - v >= off || (st.lightBase != null && v - (st.lightBase as BigDecimal) < off)) { lightOff(st, t, fx); return }
            st.lightLevel = v
        }
        return
    }
    // A light reading straight from idle is the light at once: a compressor stopping passes
    // through the light band from above, and needs the settle time (evalTime).
    String pb = prev == null ? null : bandOf(prev, cfg)
    if (band == 'light' && (pb == 'idle' || pb == 'trip' || pb == 'gap1') && !anyContactOpen(st)
            && (st.contactClosedAt == null || t > (st.contactClosedAt as long))) {
        st.lightOn = true
        st.lightAt = t
        st.lightStep = false
        return
    }
    Map sp = st.span as Map
    if (band != 'run' || pb != 'run' || t - (sp.t as long) < (cfg.rampMs as long)) return
    BigDecimal d = v - prev
    if (d >= (cfg.stepLo as BigDecimal) && d <= (cfg.stepHi as BigDecimal)) {
        st.lightOn = true
        st.lightAt = t
        st.lightStep = true
        st.lightLevel = v
        st.lightBase = prev
    }
}

void lightOff(Map st, long t, List<Map> fx) {
    st.lightOn = false
    st.lightAt = null
    st.lightStep = false
    st.lightLevel = null
    st.lightBase = null
    st.lightCheckAt = null
    st.lightCheckFrom = null
    st.lightOffAt = t
    st.refreshAt = null
    if (st.ajar && !anyContactOpen(st)) clearAjar(st, t, fx)
}

// The run level the light shows against: the 95th percentile of the readings standing 75 s into
// recent runs with no light, once 10 runs are known.
BigDecimal runLevel(Map st) {
    List l = (st.runLevels ?: []) as List
    return l.size() >= 10 ? percentile(l, 0.95) : null
}

boolean undecided(Map st) {
    Map sp = st.span as Map
    return sp != null && (sp.band == 'surge' || (sp.band == 'run' && !st.runGood))
}

void failStart(Map st, long t, boolean relay, Map cfg, List<Map> fx) {
    Map att = st.att as Map
    fx << [e: 'fail', t: att.start, offMs: offMs(st), relay: relay]
    st.att = null
    st.attemptAt = null
    st.trippedAt = t
    st.failStreak = ((st.failStreak ?: 0) as int) + 1
    if (cfg.burstCount && (st.failStreak as int) >= (cfg.burstCount as int)) {
        raiseAlert(st, 'burst', t, "${st.failStreak} failed starts in a row", fx)
    }
}

Long offMs(Map st) {
    if (st.lastStop == null || st.attemptAt == null) return null
    return (st.attemptAt as long) - (st.lastStop as long)
}

void onContact(Map st, String door, String value, long t, Map cfg, List<Map> fx) {
    boolean wasOpen = anyContactOpen(st)
    (st.doors as Map)[door] = value
    boolean open = anyContactOpen(st)
    if (open && !wasOpen) { st.contactOpenAt = t; st.contactOpenOk = null }
    if (!open && wasOpen) {
        // A light that came on with the door (the plug can report it a moment before the contact)
        // is that door's: from the close it counts only once it has held the settle time, in the
        // light band (evalTime) or in a run with no drop (lightHeld).
        if (st.lightOn && st.lightAt != null && (st.lightAt as long) >= (st.contactOpenAt as long) - 3000L) {
            st.lightOn = false
            if (st.lightLevel != null) st.lightHeld = true
            else { st.lightAt = null; st.lightStep = false }
        }
        st.contactOpenAt = null
        st.contactClosedAt = t
        st.contactOpenOk = null
        if (st.ajar && !st.lightOn) clearAjar(st, t, fx)
    }
}

// Where the light's evidence starts: when it came on (before that, its first reading), or the
// last contact closing after it. A light reading taken while a door contact was open is that
// door's light; once the contacts close, it stands only until the plug's next report, so it
// counts from the close.
long lightFrom(Map st) {
    long s = st.lightOn && st.lightAt != null ? (st.lightAt as long) : ((st.span as Map).t as long)
    return st.contactClosedAt != null && (st.contactClosedAt as long) > s ? (st.contactClosedAt as long) : s
}

boolean anyContactOpen(Map st) { (st.doors as Map).values().any { it == 'open' } }

void onSwitch(Map st, String value, long t, boolean commanded, List<Map> fx) {
    if (value == st.sw) return
    st.sw = value
    fx << [e: 'relay', value: value, t: t]
    if (value == 'off') {
        if (st.att != null) (st.att as Map).relayOff = true
        if (!commanded) raiseAlert(st, 'relayTrip', t, 'the plug switched itself off', fx)
    } else {
        clearAlert(st, 'relayTrip', t, fx)
    }
}

// Conditions that change with time alone: a run or defrost that has held, an attempt whose trip
// window has passed, a light that has settled, and the timed alerts.
void evalTime(Map st, Map cfg, long now, List<Map> fx) {
    Map sp = st.span as Map
    long held = sp == null ? 0L : now - (sp.t as long)
    if (sp != null && sp.band == 'run' && !st.runGood && held >= (cfg.settleMs as long)) {
        st.runGood = true
        st.runStart = sp.t
        fx << [e: 'good', t: sp.t, offMs: offMs(st)]
        st.att = null
        st.attemptAt = null
        st.trippedAt = null
        st.failStreak = 0
        clearAlert(st, 'stalled', now, fx)
        clearAlert(st, 'burst', now, fx)
        clearAlert(st, 'notCooling', now, fx)
    }
    Map att = st.att as Map
    // At the trip window's end the reading that stands decides: a run still settling becomes a
    // good start or ends short, a surge still standing waits for the next report (the plug can
    // report late), and anything lower means the start failed.
    if (att != null && !undecided(st) && now - (att.lastSurge as long) > (cfg.tripWindowMs as long)) {
        // No trip reading and no run: the start failed without the trip band (the relay cut it,
        // or idle reads below the trip band on this fridge).
        failStart(st, now, att.relayOff == true, cfg, fx)
    }
    if (sp != null && sp.band == 'defrost' && !st.defrostOn && held >= (cfg.defrostSettleMs as long)) {
        st.defrostOn = true
        fx << [e: 'defrost', start: sp.t]
        clearAlert(st, 'noDefrost', now, fx)
    }
    if (sp != null && sp.band == 'light' && !st.lightOn && !anyContactOpen(st) && now - lightFrom(st) >= (cfg.settleMs as long)) {
        st.lightAt = lightFrom(st)
        st.lightOn = true
        st.lightStep = false
    }
    if (st.lightHeld && !anyContactOpen(st) && now - (st.contactClosedAt as long) >= (cfg.settleMs as long)) {
        st.lightHeld = false
        st.lightOn = true
        st.lightAt = st.contactClosedAt
        st.lightStep = true
    }
    long ajarMs = cfg.ajarMs as long

    // The level a run settles at, learned from runs with no light.
    if (sp != null && sp.band == 'run' && st.runGood && st.levelSpan != sp.t && now - (sp.t as long) >= (cfg.startCheckMs as long)) {
        st.levelSpan = sp.t
        if (!st.lightOn && st.lastV != null) {
            List l = ((st.runLevels ?: []) as List) + [st.lastV]
            st.runLevels = l.size() > 30 ? l[-30..-1] : l
        }
    }
    // A run that began with the light on: past its ramp, a level well above the fridge's own run
    // level is the light still on; otherwise the door closed when the compressor started.
    if (st.lightCheckAt != null && now >= (st.lightCheckAt as long)) {
        st.lightCheckAt = null
        BigDecimal lvl = runLevel(st)
        BigDecimal v = numOrNull(st.lastV)
        if (sp != null && sp.band == 'run' && lvl != null && v != null && v >= lvl + (cfg.lightMarginW as BigDecimal)) {
            st.lightLevel = v
            st.lightBase = lvl
            st.lightCheckFrom = null
            if (!st.ajar && !anyContactOpen(st) && now - lightFrom(st) >= ajarMs) raiseAjar(st, cfg, now, 'light', fx)
        } else if (sp != null && sp.band == 'run') {
            lightOff(st, (st.lightCheckFrom ?: sp.t) as long, fx)
        }
    }
    List<Map> pend = (st.pend ?: []) as List<Map>
    if (pend) {
        List<Map> due = pend.findAll { now - (it.end as long) >= (cfg.pendMs as long) }
        fx.addAll(due)
        st.pend = pend - due
    }

    // Door ajar: a contact open, or the light, for the limit. On the light alone, a refresh first.
    if (anyContactOpen(st) && !st.ajar && now - (st.contactOpenAt as long) >= ajarMs) raiseAjar(st, cfg, now, 'contact', fx)
    if (st.lightOn && st.lightCheckFrom == null && !st.ajar && !anyContactOpen(st) && st.refreshAt == null && now - lightFrom(st) >= ajarMs && st.lightRefreshed != lightFrom(st)) {
        st.refreshAt = now
        st.lightRefreshed = lightFrom(st)
        fx << [e: 'refresh', t: now]
    }
    if (st.refreshAt != null && now - (st.refreshAt as long) >= (cfg.refreshWaitMs as long)) {
        st.refreshAt = null
        raiseAlert(st, 'plugSilent', now, 'the plug did not answer a refresh; its last reading showed the light on', fx)
    }
    if (st.ajar && cfg.ajarRepeatMs && now >= (st.ajarNext as long)) {
        st.ajarNext = (st.ajarNext as long) + (cfg.ajarRepeatMs as long)
        fx << [e: 'alert', name: 'doorAjar', on: true, t: now, repeat: true, text: ajarText(st)]
    }

    // The bulb check: a contact open 10 s while the compressor is off and no light shows. A run
    // shows the bulb working when its step is seen, and can't show it failed: a short opening
    // can fall between the plug's reports.
    if (cfg.hasContacts && anyContactOpen(st) && st.contactOpenOk == null && now - (st.contactOpenAt as long) >= (cfg.lightCheckMs as long)) {
        if (sp != null && (sp.band == 'idle' || sp.band == 'trip')) { st.contactOpenOk = false; st.lightOk = false }
        else if (sp != null && (sp.band == 'light' || (sp.band == 'run' && st.lightOn && st.lightLevel != null))) { st.contactOpenOk = true; st.lightOk = true }
    }

    evalWarm(st, cfg, now, fx)
    // A long run matters only if the fridge does not cool, which a live sensor shows: then the
    // warm-and-not-cooling alert speaks for the run.
    if (st.runGood && now - (st.runStart as long) >= (cfg.longRunMs as long)) {
        long ran = (now - (st.runStart as long)).intdiv(60000L)
        if (!(cfg.tempHolds && tempLive(st, cfg, now))) raiseAlert(st, 'longRun', now, "running for ${ran} min", fx)
        else if (st.longHeld != st.runStart && !(st.alerts as Map).longRun) {
            st.longHeld = st.runStart
            fx << [e: 'longHeld', t: now, minutes: ran]
        }
    }
    if (st.trippedAt != null && now - (st.trippedAt as long) >= (cfg.stallMs as long)) {
        raiseAlert(st, 'stalled', now, 'no good start since the compressor tripped', fx)
    }
    // Not cooling: no run for the limit, outside a defrost, with the relay on.
    long quiet = idleSince(st)
    if (cfg.notCoolingMs && quiet > 0 && !st.runGood && !st.defrostOn && st.sw == 'on' && now - quiet >= (cfg.notCoolingMs as long)) {
        raiseAlert(st, 'notCooling', now, "no compressor run for ${(now - quiet).intdiv(60000L)} min", fx)
    }
    if (cfg.noDefrostMs && st.lastDefrostEnd != null && !st.defrostOn && now - (st.lastDefrostEnd as long) >= (cfg.noDefrostMs as long)) {
        raiseAlert(st, 'noDefrost', now, "no defrost for ${(now - (st.lastDefrostEnd as long)).intdiv(3600000L)} h", fx)
    }
    if (cfg.defrostLongMs && st.defrostOn && sp != null && now - (sp.t as long) >= (cfg.defrostLongMs as long)) {
        raiseAlert(st, 'defrostLong', now, "defrost running for ${(now - (sp.t as long)).intdiv(60000L)} min", fx)
    }
    if (st.reportAt != null && now - (st.reportAt as long) >= (cfg.silentMs as long)) {
        raiseAlert(st, 'plugSilent', now, "no reading for ${(now - (st.reportAt as long)).intdiv(60000L)} min", fx)
    }
}

void raiseAjar(Map st, Map cfg, long t, String why, List<Map> fx) {
    if (st.ajar) return
    st.ajar = true
    st.ajarWhy = why
    st.ajarNext = t + ((cfg.ajarRepeatMs ?: 0) as long)
    (st.alerts as Map).doorAjar = t
    fx << [e: 'alert', name: 'doorAjar', on: true, t: t, repeat: false, text: ajarText(st)]
}

String ajarText(Map st) { st.ajarWhy == 'light' ? 'the light has been on for the limit' : 'a door contact has been open for the limit' }

void clearAjar(Map st, long t, List<Map> fx) {
    st.ajar = false
    st.ajarWhy = null
    st.ajarNext = null
    (st.alerts as Map).remove('doorAjar')
    fx << [e: 'alert', name: 'doorAjar', on: false, t: t, repeat: false, text: 'the door is closed']
}

void raiseAlert(Map st, String name, long t, String text, List<Map> fx) {
    Map a = st.alerts as Map
    if (a.containsKey(name)) return
    a[name] = t
    fx << [e: 'alert', name: name, on: true, t: t, repeat: false, text: text]
}

void clearAlert(Map st, String name, long t, List<Map> fx) {
    Map a = st.alerts as Map
    if (!a.containsKey(name)) return
    a.remove(name)
    fx << [e: 'alert', name: name, on: false, t: t, repeat: false, text: 'back to normal']
}

// The fridge state and door, from the episode state; an attr effect for each change.
void publish(Map st, Map cfg, long now, List<Map> fx) {
    Map sp = st.span as Map
    String fs
    if (st.sw == 'off') fs = 'off'
    else if (st.defrostOn) fs = 'defrost'
    else if (st.runGood) fs = 'running'
    else if (st.att != null) fs = 'starting'
    else if ((st.alerts as Map).stalled) fs = 'stalled'
    else if (st.trippedAt != null) fs = 'tripped'
    else if (sp == null) fs = null
    else fs = 'idle'
    if (fs != null && fs != st.fs) { st.fs = fs; fx << [e: 'attr', name: 'fridgeState', value: fs] }
    String door = (anyContactOpen(st) || st.lightOn) ? 'open' : 'closed'
    if (door != st.door) {
        st.door = door
        fx << [e: 'attr', name: 'door', value: door]
        if (door == 'open') {
            st.openAt = anyContactOpen(st) ? st.contactOpenAt : (st.lightAt ?: now)
            st.openContact = anyContactOpen(st)
            st.openStep = !anyContactOpen(st) && st.lightStep == true
        } else if (st.openAt != null) {
            closeOpening(st, cfg, fx)
        }
    } else if (door == 'open' && anyContactOpen(st)) {
        st.openContact = true
        st.openStep = false
    }
    if (!cfg.hasContacts) return
    String lo = st.lightOk ? 'true' : 'false'
    if (lo != st.lightOkPub) { st.lightOkPub = lo; fx << [e: 'attr', name: 'lightOk', value: lo] }
    String co = st.contactOk ? 'true' : 'false'
    if (co != st.contactOkPub) { st.contactOkPub = co; fx << [e: 'attr', name: 'contactOk', value: co] }
}

// An opening ends when the last of its contacts closed or its light went off. One seen only as a
// step in a run is counted once the run has gone on pendMs past it, and not when the light ended
// with the run: the compressor's reading before it stops can rise by a light's size.
void closeOpening(Map st, Map cfg, List<Map> fx) {
    long end = Math.max((st.contactClosedAt ?: 0L) as long, (st.lightOffAt ?: 0L) as long)
    long start = st.openAt as long
    if (end < start) end = start
    Map o = [e: 'opening', start: start, end: end, light: st.openContact != true]
    boolean step = st.openStep == true
    boolean ramp = st.openRamp == true && st.openContact != true
    st.openAt = null; st.openContact = false; st.openStep = false; st.openRamp = false
    if (ramp) return
    if (!step) { fx << o; return }
    Map sp = st.span as Map
    if (sp != null && sp.band == 'run') st.pend = ((st.pend ?: []) as List<Map>) + [o]
    else if (st.runSpanEnd == null || end - (st.runSpanEnd as long) >= (cfg.settleMs as long)) fx << o
}

// Since when the compressor has not run: the last run's end, or the first reading seen. 0 if unknown.
long idleSince(Map st) {
    if (st.lastStop != null) return st.lastStop as long
    return (st.firstReportAt ?: 0L) as long
}

// After a gap in the readings (a hub restart): the open span, attempt, run, defrost and light are
// dropped without being recorded, since their ends were not seen. The next reading starts over.
Map resetAfterGap(Map st) {
    st.span = null; st.att = null; st.attemptAt = null; st.runGood = false; st.runStart = null
    if (st.defrostOn && st.warm != null) (st.warm as Map).from = null   // its end was not seen: the wait starts at the next check
    st.defrostOn = false; st.lightOn = false; st.refreshAt = null
    st.lightAt = null; st.lightStep = false; st.lightLevel = null; st.lightBase = null; st.lightCheckAt = null; st.lightCheckFrom = null
    st.lastV = null; st.pend = []; st.lightHeld = false
    return st
}

// The earliest time at which evalTime could change something, or null.
Long nextWake(Map st, Map cfg, long now) {
    List<Long> w = []
    Map sp = st.span as Map
    if (sp != null) {
        long s = sp.t as long
        if (sp.band == 'run' && !st.runGood) w << s + (cfg.settleMs as long)
        if (sp.band == 'defrost' && !st.defrostOn) w << s + (cfg.defrostSettleMs as long)
        if (sp.band == 'light' && !st.lightOn && !anyContactOpen(st)) w << lightFrom(st) + (cfg.settleMs as long)
        if (sp.band == 'run' && st.runGood && st.levelSpan != sp.t) w << s + (cfg.startCheckMs as long)
    }
    if (st.lightOn && st.lightCheckFrom == null && !st.ajar && !anyContactOpen(st) && st.refreshAt == null && st.lightRefreshed != lightFrom(st)) w << lightFrom(st) + (cfg.ajarMs as long)
    if (st.lightCheckAt != null) w << (st.lightCheckAt as long)
    if (st.lightHeld && !anyContactOpen(st)) w << (st.contactClosedAt as long) + (cfg.settleMs as long)
    ((st.pend ?: []) as List<Map>).each { w << (it.end as long) + (cfg.pendMs as long) }
    if (st.att != null && !undecided(st)) w << ((st.att as Map).lastSurge as long) + (cfg.tripWindowMs as long) + 1L
    if (anyContactOpen(st) && !st.ajar) w << (st.contactOpenAt as long) + (cfg.ajarMs as long)
    if (cfg.hasContacts && anyContactOpen(st) && st.contactOpenOk == null) w << (st.contactOpenAt as long) + (cfg.lightCheckMs as long)
    if (st.refreshAt != null) w << (st.refreshAt as long) + (cfg.refreshWaitMs as long)
    if (st.ajar && cfg.ajarRepeatMs) w << (st.ajarNext as long)
    if (st.runGood && !(st.alerts as Map).longRun) {
        w << (st.runStart as long) + (cfg.longRunMs as long)
        if (cfg.tempHolds && st.tempAt != null) w << (st.tempAt as long) + (cfg.silentMs as long)
    }
    // From the first check on, the averages move with time: every minute, only in a warm episode.
    if (cfg.warmLimit != null && warmJudged(st) && (st.warm as Map).from != null) {
        long first = warmFirstCheck(st.warm as Map, cfg)
        w << (now < first ? first : first + ((now - first).intdiv(60000L) + 1L) * 60000L)
    }
    if (st.trippedAt != null && !(st.alerts as Map).stalled) w << (st.trippedAt as long) + (cfg.stallMs as long)
    if (st.reportAt != null && !(st.alerts as Map).plugSilent) w << (st.reportAt as long) + (cfg.silentMs as long)
    if (cfg.notCoolingMs && idleSince(st) > 0 && !st.runGood && !(st.alerts as Map).notCooling) w << idleSince(st) + (cfg.notCoolingMs as long)
    if (cfg.noDefrostMs && st.lastDefrostEnd != null && !(st.alerts as Map).noDefrost) w << (st.lastDefrostEnd as long) + (cfg.noDefrostMs as long)
    if (cfg.defrostLongMs && st.defrostOn && sp != null && !(st.alerts as Map).defrostLong) w << (sp.t as long) + (cfg.defrostLongMs as long)
    List<Long> future = w.findAll { it > now }
    return future ? future.min() : null
}

// ── Daily figures (design §6.2) ──
// A day's counters, from the effects of stepFridge. quickMs: an attempt this soon after a stop is
// a quick restart.
Map newDay(long start) {
    return [start: start, good: 0, failed: 0, quick: 0, quickFailed: 0, relayTrips: 0, defrosts: 0,
            runMs: 0L, runs: [], recoveryRuns: [], defrostMins: [], doorOpens: 0, doorOpenMs: 0L, doorLight: 0]
}

void tally(Map day, List<Map> fx, long quickMs) {
    fx.each { Map e ->
        if (e.e == 'good' || e.e == 'fail') {
            boolean quick = e.offMs != null && (e.offMs as long) < quickMs
            if (e.e == 'good') day.good = (day.good as int) + 1
            else day.failed = (day.failed as int) + 1
            if (quick) day.quick = (day.quick as int) + 1
            if (quick && e.e == 'fail') day.quickFailed = (day.quickFailed as int) + 1
        } else if (e.e == 'runEnd') {
            long len = (e.end as long) - (e.start as long)
            day.runMs = (day.runMs as long) + len
            BigDecimal min = (len / 60000.0G).setScale(1, BigDecimal.ROUND_HALF_UP)
            if (e.recovery) (day.recoveryRuns as List) << min else (day.runs as List) << min
        } else if (e.e == 'defrostEnd') {
            day.defrosts = (day.defrosts as int) + 1
            (day.defrostMins as List) << (((e.end as long) - (e.start as long)) / 60000.0G).setScale(1, BigDecimal.ROUND_HALF_UP)
        } else if (e.e == 'relay' && e.value == 'off') {
            day.relayTrips = (day.relayTrips as int) + 1
        } else if (e.e == 'opening') {
            day.doorOpens = ((day.doorOpens ?: 0) as int) + 1
            day.doorOpenMs = ((day.doorOpenMs ?: 0L) as long) + ((e.end as long) - (e.start as long))
            if (e.light) day.doorLight = ((day.doorLight ?: 0) as int) + 1
        }
    }
}

// The day's row for the 35-day ring and the CSV: counts and run percentiles, no lists.
Map dayRow(Map day, long end) {
    List runs = day.runs as List
    long span = end - (day.start as long)
    return [start: day.start, good: day.good, failed: day.failed, quick: day.quick, quickFailed: day.quickFailed,
            relayTrips: day.relayTrips, defrosts: day.defrosts,
            duty: span > 0 ? ((day.runMs as long) * 100.0G / span).setScale(1, BigDecimal.ROUND_HALF_UP) : null,
            runMedian: percentile(runs, 0.5), runP90: percentile(runs, 0.9), runP99: percentile(runs, 0.99),
            recoveryMax: (day.recoveryRuns as List) ? (day.recoveryRuns as List).max() : null,
            defrostMin: (day.defrostMins as List) ? (day.defrostMins as List).max() : null,
            doorOpens: day.doorOpens ?: 0, doorOpenMin: (((day.doorOpenMs ?: 0L) as long) / 60000.0G).setScale(1, BigDecimal.ROUND_HALF_UP),
            doorLight: day.doorLight ?: 0]
}

// The local midnight that began the day holding t.
long localMidnight(long t, TimeZone tz) {
    Calendar c = Calendar.getInstance(tz)
    c.setTimeInMillis(t)
    c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
    return c.getTimeInMillis()
}

// A day closes once, after the midnight that ends it. A day that began today is not due, so a
// second close the same night (saving the app picks the close time again) does nothing.
boolean dayDue(Map day, long now, TimeZone tz) {
    return day?.start != null && (day.start as long) < localMidnight(now, tz)
}

// The date a row is filed under: the day before the close's date, the day that ended at the
// midnight before it. A day closes once per date (dayDue), so no two rows share a date; a close
// that was missed puts both days in the row filed under the later one.
String dayLabel(long close, TimeZone tz) {
    return new Date(localMidnight(close, tz) - 1L).format('yyyy-MM-dd', tz)
}

// A ring row that began on the open day's date was closed too early (a second close the same
// night). Folds it back: its counts, running and door time go to the open day, which then starts
// at the row's start. Its run lengths are lost, as the row keeps only percentiles.
// Returns [ring:, day:, folded: true|false].
Map foldEarlyRow(List ring, Map day, TimeZone tz) {
    if (!ring || day?.start == null) return [ring: ring, day: day, folded: false]
    Map row = ring[-1] as Map
    long rs = row.start as long, ds = day.start as long
    if (rs > ds || localMidnight(rs, tz) != localMidnight(ds, tz)) return [ring: ring, day: day, folded: false]
    Map d = new LinkedHashMap(day)
    ['good', 'failed', 'quick', 'quickFailed', 'relayTrips', 'defrosts', 'doorOpens', 'doorLight'].each { String k ->
        d[k] = ((d[k] ?: 0) as int) + ((row[k] ?: 0) as int)
    }
    if (row.duty != null) d.runMs = ((d.runMs ?: 0L) as long) + ((row.duty as BigDecimal) * (ds - rs) / 100G).longValue()
    if (row.doorOpenMin != null) d.doorOpenMs = ((d.doorOpenMs ?: 0L) as long) + ((row.doorOpenMin as BigDecimal) * 60000G).longValue()
    if (row.recoveryMax != null) d.recoveryRuns = ((d.recoveryRuns ?: []) as List) + [row.recoveryMax]
    if (row.defrostMin != null) d.defrostMins = ((d.defrostMins ?: []) as List) + [row.defrostMin]
    d.start = rs
    return [ring: ring.size() > 1 ? ring[0..-2] : [], day: d, folded: true]
}

// The value at fraction p of the sorted list (nearest rank), or null for an empty list.
BigDecimal percentile(List values, double p) {
    if (!values) return null
    List s = values.collect { it as BigDecimal }.sort()
    int i = Math.min(s.size() - 1, Math.max(0, (int) Math.ceil(p * s.size()) - 1))
    return s[i] as BigDecimal
}

// The Wilson score interval of k successes in n, 95 %, as percentages [lo, hi]; null for n = 0.
List wilson(int k, int n) {
    if (n <= 0) return null
    double z = 1.96d, ph = k / (double) n, z2 = z * z
    double den = 1 + z2 / n
    double mid = (ph + z2 / (2 * n)) / den
    double half = z * Math.sqrt(ph * (1 - ph) / n + z2 / (4.0d * n * n)) / den
    return [Math.max(0d, mid - half) * 100, Math.min(1d, mid + half) * 100].collect {
        new BigDecimal(it as double).setScale(1, BigDecimal.ROUND_HALF_UP)
    }
}

// The 28-day figures over the last rows of the ring (each a dayRow).
Map window28(List<Map> rows) {
    List<Map> w = rows.size() > 28 ? rows[-28..-1] : rows
    int good = w.sum { it.good as int } ?: 0, fail = w.sum { it.failed as int } ?: 0
    int quick = w.sum { it.quick as int } ?: 0, quickFailed = w.sum { it.quickFailed as int } ?: 0
    int n = good + fail
    return [days: w.size(), attempts: n, failed: fail,
            failedShare: n ? (fail * 100.0G / n).setScale(1, BigDecimal.ROUND_HALF_UP) : null, failedCi: wilson(fail, n),
            quickShare: n ? (quick * 100.0G / n).setScale(1, BigDecimal.ROUND_HALF_UP) : null,
            quickFailedShare: quick ? (quickFailed * 100.0G / quick).setScale(1, BigDecimal.ROUND_HALF_UP) : null,
            relayTrips: w.sum { it.relayTrips as int } ?: 0,
            runP99: w.collect { it.runP99 }.findAll { it != null }.max()]
}

// The power-levels block (shared/power-levels.groovy; scripts/shared_sync.groovy keeps it).

@CompileStatic
BigDecimal numOrNull(Object o) {
    if (o instanceof Number) return new BigDecimal(o.toString())
    if (o instanceof String && ((String) o).trim().isBigDecimal()) return new BigDecimal(((String) o).trim())
    return null
}

// The state a reading falls in, or null above the ceiling. A reading inside the current state's
// band widened by the hysteresis keeps the current state.
@CompileStatic
String classify(BigDecimal w, List<Map> states, BigDecimal ceiling, BigDecimal hyst, String cur) {
    if (ceiling != null && w > ceiling) return null
    int j = states.findIndexOf { Map s -> s.name == cur }
    if (j >= 0) {
        BigDecimal lo = j == 0 ? null : (numOrNull(states[j].from) - hyst)
        BigDecimal hi = j == states.size() - 1 ? null : (numOrNull(states[j + 1].from) + hyst)
        if ((lo == null || w >= lo) && (hi == null || w < hi)) return cur
    }
    int i = 0
    for (int k = 1; k < states.size(); k++) if (w >= numOrNull(states[k].from)) i = k
    return states[i].name as String
}

// A reading equal to the one held does not restart its hold: a repeat (a refresh) confirms it.
@CompileStatic
Map takeReading(Map last, BigDecimal v, long t) {
    if (last != null && numOrNull(last.v) == v) return last
    return [v: v, t: t]
}

// The power meter reports when its reading changes by a set step (send-on-delta), so the last
// reading stands until the next one. A reading that has held for settleMs is steady and sets the
// state; surges and ramps are replaced before they settle. A reading above the ceiling sets
// 'unknown' once it has held for unknownMs.
// last: [v: watts, t: epoch ms] or null. Returns [cur: state name or null, wakeAt: epoch ms or null].
@CompileStatic
Map stepState(String cur, Map last, Map cfg, long now) {
    if (last == null) return [cur: cur, wakeAt: null]
    long t = last.t as long
    String cls = classify(numOrNull(last.v), cfg.states as List<Map>, cfg.ceiling as BigDecimal,
                          (cfg.hyst ?: 0G) as BigDecimal, cur)
    long need = cls == null ? (cfg.unknownMs as long) : (cfg.settleMs as long)
    if (now - t < need) return [cur: cur, wakeAt: t + need]
    return [cur: cls ?: 'unknown', wakeAt: null]
}

// ── End core ──────────────────────────────────────────────────────────

// ── Logging ───────────────────────────────────────────────────────────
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
