// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

import groovy.transform.Field
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

@Field static final String CODE_VERSION = "0.0.6"

// File name used by uploadHubFile / downloadHubFile for durable history storage.
// The file survives app reinstall and can be inspected/downloaded from File Manager.
@Field static final String HISTORY_FILE = "battery-change-logger.json"

// Fields that must be present in the /device/fullJson response before we attempt
// the /device/update POST. If any are missing it likely means a firmware change
// broke the field mapping; we skip the notes update and warn rather than send
// a malformed request.
@Field static final List<String> REQUIRED_DEVICE_FIELDS = [
    "id", "version", "name", "label", "deviceNetworkId", "deviceTypeId", "locationId", "hubId"
]

definition(
    name: "Battery Change Logger",
    namespace: "iamtrep",
    author: "pj",
    description: "Monitors battery levels and logs replacements to app history and an on-hub JSON file",
    menu: "Apps", // new in platform 2.5.0
    category: "Utility",
    singleThreaded: true,
    singleInstance: true,   // one constant history file: a second instance would overwrite the first's entries
    iconUrl: "",
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/BatteryChangeLogger.groovy",
    iconX2Url: ""
)

preferences {
    page(name: "mainPage")
    page(name: "historyPage")
}

Map mainPage() {
    dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
        section("App Name", hideable: true, hidden: true) {
            label title: "Set App Label", required: false
        }
        section("Devices", hideable: true, hidden: false) {
            input "batteryDevices", "capability.battery",
                title: "Devices to monitor",
                required: true, multiple: true
        }
        section("Settings", hideable: true, hidden: false) {
            input "threshold", "number",
                title: "Battery increase threshold (%)",
                description: "Treat a battery level increase of at least this amount as a replacement",
                required: true, defaultValue: 20, range: "1..99"
            paragraph "<span style='color:var(--hubitat-validation-color, #d32f2f)'>EXPERIMENTAL</span>"
            input "updateDeviceNotes", "bool",
                title: "Update device notes on replacement",
                description: "Append a timestamped entry to the device's Notes field when a replacement is detected",
                defaultValue: true, required: false
        }
        section("Notifications", hideable: true, hidden: false) {
            input "notifyDevice", "capability.notification",
                title: "Notification device (optional)",
                required: false, multiple: false
            if (notifyDevice) {
                input "notifyIntervalDays", "number",
                    title: "Notify if battery lasted fewer than (days) - 0 to always notify",
                    description: "Send a notification when the interval since the previous replacement is shorter than this many days. Use 0 to always notify (useful for testing).",
                    required: false, range: "0..3650"
            }
        }

        Map history = state.replacementHistory
        if (history) {
            // Sort devices by most recent entry date, newest first
            List<String> deviceIds = history.keySet().toList()
            deviceIds.sort { String a, String b ->
                String dateA = ((history[a] as List).max { it.date })?.date ?: ""
                String dateB = ((history[b] as List).max { it.date })?.date ?: ""
                dateB <=> dateA
            }
            section("Replacement History", hideable: true, hidden: false) {
                // Summary table: one row per device, latest entry only
                String td = "style='border:1px solid var(--surface-border);padding:4px 8px'"
                String tdC = "style='border:1px solid var(--surface-border);padding:4px 8px;text-align:center'"
                String table = "<table style='border-collapse:collapse;width:100%'>" +
                    "<thead><tr style='background:var(--surface-200)'>" +
                    "<th ${td}>Device</th><th ${td}>Last Changed</th>" +
                    "<th ${tdC}>Prev</th><th ${tdC}>New</th><th ${tdC}>Notes</th>" +
                    "</tr></thead><tbody>"
                deviceIds.each { String deviceId ->
                    List entries = ((history[deviceId] ?: []) as List).sort { a, b -> b.date <=> a.date }
                    if (!entries) return
                    Map latest = entries[0] as Map
                    String deviceLabel = (latest.label ?: deviceId) as String
                    String notesCell = ""
                    if (latest.containsKey("notesUpdated")) {
                        notesCell = latest.notesUpdated ? "&#10003;" : "&#10007;"
                    }
                    table += "<tr>" +
                        "<td ${td}><a href='/device/edit/${deviceId}'>${escapeHtml(deviceLabel)}</a></td>" +
                        "<td ${td}>${latest.date}</td>" +
                        "<td ${tdC}>${latest.oldLevel}%</td>" +
                        "<td ${tdC}>${latest.newLevel}%</td>" +
                        "<td ${tdC}>${notesCell}</td>" +
                        "</tr>"
                }
                table += "</tbody></table>"
                paragraph table
                href "historyPage", title: "View full history", description: "All entries per device"
            }
        }

        section("Logging", hideable: true, hidden: true) {
            input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (settings.debugEnable) {
                input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
            }
        }
        
        section("") {
            paragraph "Version ${CODE_VERSION}"
        }
        
    }
}

Map historyPage() {
    dynamicPage(name: "historyPage", title: "Full Replacement History") {
        Map history = state.replacementHistory
        if (!history) {
            section { paragraph "No replacement history recorded yet." }
            return
        }
        List<String> deviceIds = history.keySet().toList()
        deviceIds.sort { String a, String b ->
            String dateA = ((history[a] as List).max { it.date })?.date ?: ""
            String dateB = ((history[b] as List).max { it.date })?.date ?: ""
            dateB <=> dateA
        }
        deviceIds.each { String deviceId ->
            List entries = ((history[deviceId] ?: []) as List).sort { a, b -> b.date <=> a.date }
            if (!entries) return
            String deviceLabel = (entries[0].label ?: deviceId) as String
            section(deviceLabel) {
                paragraph "<a href='/device/edit/${deviceId}'>Open device page</a>"
                String td = "style='border:1px solid var(--surface-border);padding:4px 8px'"
                String tdC = "style='border:1px solid var(--surface-border);padding:4px 8px;text-align:center'"
                String table = "<table style='border-collapse:collapse;width:100%'>" +
                    "<thead><tr style='background:var(--surface-200)'>" +
                    "<th ${td}>Date</th><th ${tdC}>Prev</th><th ${tdC}>New</th><th ${tdC}>Notes</th>" +
                    "</tr></thead><tbody>"
                entries.each { entry ->
                    String notesCell = ""
                    if ((entry as Map).containsKey("notesUpdated")) {
                        notesCell = entry.notesUpdated ? "&#10003;" : "&#10007;"
                    }
                    table += "<tr>" +
                        "<td ${td}>${entry.date}</td>" +
                        "<td ${tdC}>${entry.oldLevel}%</td>" +
                        "<td ${tdC}>${entry.newLevel}%</td>" +
                        "<td ${tdC}>${notesCell}</td>" +
                        "</tr>"
                }
                table += "</tbody></table>"
                paragraph table
            }
        }
    }
}

void installed() {
    logDebug "installed()"
    initialize()
}

void updated() {
    logDebug "updated()"
    unsubscribe()
    initialize()
    if (settings.debugEnable || settings.traceEnable) runIn(1800, "logsOff")
}

void uninstalled() {
    logDebug "uninstalled()"
}

void initialize() {
    checkVersion(false)
    app.removeSetting("logLevel")
    logDebug "initialize()"
    if (state.batteryLevels == null) {
        state.batteryLevels = [:]
    }
    // If state history is absent (e.g., after reinstall), attempt to restore from file.
    // This makes the file the authoritative long-term record. A failed read is retried here
    // until it succeeds; meanwhile no save may replace the file.
    if (!state.replacementHistory || state.historyFileUnreadable) {
        Map result = loadHistoryFromFile()
        if (result.status == "content") {
            Map fileHistory = result.devices as Map
            state.replacementHistory = fileHistory + ((state.replacementHistory ?: [:]) as Map)
            state.historyFileUnreadable = false
            logCfg "Restored replacement history from ${HISTORY_FILE} (${fileHistory.size()} device(s))"
        } else if (result.status == "absent") {
            state.replacementHistory = state.replacementHistory ?: [:]
            state.historyFileUnreadable = false
        } else {
            state.replacementHistory = state.replacementHistory ?: [:]
            state.historyFileUnreadable = true
            logError "Could not read ${HISTORY_FILE} (${result.reason}); the file is left as it is and not saved to until it can be read"
        }
    }
    // Sync state to file on init so the file is created/updated even if no battery events have fired yet.
    saveHistoryToFile(state.replacementHistory as Map)
    subscribe(batteryDevices, "battery", "batteryHandler")
    seedInitialLevels()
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

// Seed current battery level for any device not yet tracked.
// Called on every initialize() so newly-added devices are picked up
// without resetting levels for devices already being tracked.
void seedInitialLevels() {
    Map levels = state.batteryLevels ?: [:]
    boolean changed = false
    batteryDevices.each { device ->
        String deviceId = device.id.toString()
        if (!levels.containsKey(deviceId)) {
            String currentVal = device.currentValue("battery")?.toString()
            if (currentVal != null) {
                levels[deviceId] = currentVal.toInteger()
                changed = true
                logDebug "Seeded ${device.displayName} at ${currentVal}%"
            }
        }
    }
    if (changed) {
        state.batteryLevels = levels
    }
}

void batteryHandler(evt) {
    checkVersion()
    String deviceId = evt.deviceId.toString()
    String deviceLabel = evt.displayName
    int newLevel = evt.value.toInteger()

    Map levels = state.batteryLevels ?: [:]
    Integer lastLevel = levels[deviceId] != null ? (levels[deviceId] as Integer) : null

    if (lastLevel != null) {
        int delta = newLevel - lastLevel
        logEvt "${deviceLabel}: ${lastLevel}% -> ${newLevel}% (delta: ${delta}%)"
        if (delta >= (settings.threshold as Integer)) {
            logInfo "Battery replacement detected on ${deviceLabel}: ${lastLevel}% -> ${newLevel}%"
            // Use now() as a unique entry ID so the async callback can find and update
            // this exact entry when the notes POST result comes back.
            long entryId = now()
            String timestamp = new Date().format("yyyy-MM-dd HH:mm", location.timeZone)
            // Check interval against the previous entry before the new one is appended
            if (notifyDevice && settings.notifyIntervalDays != null) {
                checkIntervalAndNotify(deviceId, deviceLabel, lastLevel, newLevel, settings.notifyIntervalDays as int)
            }
            // Persist to history (state + file) — authoritative record, no API dependency.
            addToHistory(deviceId, deviceLabel, lastLevel, newLevel, entryId, timestamp)
            // Best-effort: also append the entry to device notes via the internal API.
            if (updateDeviceNotes != false) {
                fetchDeviceAndLog(deviceId, deviceLabel, lastLevel, newLevel, entryId, timestamp)
            }
        }
    } else {
        logEvt "${deviceLabel}: first reading, seeding at ${newLevel}%"
    }

    // Always update stored level so the next event has an accurate baseline
    levels[deviceId] = newLevel
    state.batteryLevels = levels
}

// Compare the current replacement against the previous one for this device and notify if
// the interval is shorter than thresholdDays. Called before addToHistory so the last
// entry in the list is still the previous replacement, not the current one.
// Uses entry.id (epoch ms from now()) for the interval — no timezone-sensitive parsing needed.
private void checkIntervalAndNotify(String deviceId, String deviceLabel, int oldLevel, int newLevel, int thresholdDays) {
    List entries = (state.replacementHistory?.get(deviceId) ?: []) as List
    boolean hasHistory = !entries.isEmpty()
    if (!hasHistory && thresholdDays != 0) {
        logDebug "${deviceLabel}: no previous replacement on record, skipping interval check"
        return
    }
    int elapsedDays = 0
    if (hasHistory) {
        Map lastEntry = entries.last() as Map
        long elapsedMs = now() - (lastEntry.id as long)
        elapsedDays = elapsedMs.intdiv(1000L * 60 * 60 * 24) as int
    }
    logDebug "${deviceLabel}: ${hasHistory ? "${elapsedDays}d since last replacement" : "no prior history"} (notify threshold: ${thresholdDays}d)"
    if (thresholdDays == 0 || elapsedDays < thresholdDays) {
        String msg = thresholdDays == 0
            ? "Battery changed: ${deviceLabel} ${oldLevel}% -> ${newLevel}%"
            : "Short battery life: ${deviceLabel} replaced after only ${elapsedDays} day${elapsedDays == 1 ? '' : 's'} " +
              "(threshold: ${thresholdDays}d). ${oldLevel}% -> ${newLevel}%"
        notifyDevice.deviceNotification(msg)
        logCmd "Interval notification sent for ${deviceLabel}: ${elapsedDays}d since last replacement"
    }
}

// Append a new entry to state.replacementHistory and persist to file.
// No notesUpdated key is set here — it is stamped later by updateNotesStatus()
// once the async notes POST completes (or fails). Entries accumulate without a cap;
// the file is the authoritative long-term store.
private void addToHistory(String deviceId, String deviceLabel, int oldLevel, int newLevel, long entryId, String timestamp) {
    Map history = state.replacementHistory ?: [:]
    List entries = (history[deviceId] ?: []) as List
    entries << [id: entryId, date: timestamp, label: deviceLabel, oldLevel: oldLevel, newLevel: newLevel]
    history[deviceId] = entries
    state.replacementHistory = history
    saveHistoryToFile(history)
}

// Find the history entry by ID, stamp the notes outcome, and persist to file.
// Called from every success and failure path in the async notes-update chain.
private void updateNotesStatus(String deviceId, long entryId, boolean success) {
    Map history = state.replacementHistory ?: [:]
    List entries = (history[deviceId] ?: []) as List
    int idx = entries.findIndexOf { (it.id as long) == entryId }
    if (idx >= 0) {
        // Map + Map merges entries, right side wins on duplicate keys
        entries[idx] = entries[idx] + [notesUpdated: success]
        history[deviceId] = entries
        state.replacementHistory = history
        saveHistoryToFile(history)
    }
}

// ---- File persistence ----

// Serialize the history map to a versioned JSON document and upload to hub file storage.
// Best-effort: logs a warning on failure but does not throw — state is already updated.
// Skipped while the file could not be read, so an unread history is never overwritten.
private void saveHistoryToFile(Map history) {
    if (state.historyFileUnreadable) {
        logWarn "Not saving history to ${HISTORY_FILE}: the existing file could not be read"
        return
    }
    try {
        String json = JsonOutput.toJson([version: 1, devices: history])
        uploadHubFile(HISTORY_FILE, json.getBytes("UTF-8"))
        logDebug "History persisted to ${HISTORY_FILE}"
    } catch (Exception e) {
        logWarn "Could not save history to ${HISTORY_FILE}: ${e.message}"
    }
}

// Reads a file result as content, absent (nothing to lose, start a new file) or failed (the
// file may exist, so nothing may be written over it). errorClass is the exception's toString() (class name first),
// null when the call returned. A missing file throws NoSuchFileException or returns null
// depending on firmware; a busy file throws AccessDeniedException.
static String classifyFileRead(String errorClass, byte[] bytes) {
    if (errorClass == null) return (bytes == null || bytes.length == 0) ? "absent" : "content"
    return errorClass.startsWith("java.nio.file.NoSuchFileException") ? "absent" : "failed"
}

// Download and parse the history file. Returns [status: "content", devices: Map],
// [status: "absent"], or [status: "failed", reason: String] (read error, unparsable body,
// unknown version).
private Map loadHistoryFromFile() {
    byte[] data = null
    String errorClass = null
    String errorMsg = null
    try {
        data = downloadHubFile(HISTORY_FILE)
    } catch (Exception e) {
        errorClass = e.toString()
        errorMsg = e.message
    }
    String status = classifyFileRead(errorClass, data)
    if (status != "content") return [status: status, reason: errorMsg ?: errorClass]
    try {
        Map doc = new JsonSlurper().parseText(new String(data, "UTF-8")) as Map
        if ((doc.version as int) != 1) return [status: "failed", reason: "unrecognised version ${doc.version}"]
        return [status: "content", devices: (doc.devices ?: [:]) as Map]
    } catch (Exception e) {
        return [status: "failed", reason: "unparsable: ${e.message}"]
    }
}

// ---- Device notes update (Steps 1-3) ----

// Step 1: fetch the current device JSON so we can echo all fields back in the POST
void fetchDeviceAndLog(String deviceId, String deviceLabel, int oldLevel, int newLevel, long entryId, String timestamp) {
    Map params = [
        uri        : "http://127.0.0.1:8080",
        path       : "/device/fullJson/${deviceId}",
        contentType: "application/json"
    ]
    Map callbackData = [
        deviceId   : deviceId,
        deviceLabel: deviceLabel,
        oldLevel   : oldLevel,
        newLevel   : newLevel,
        entryId    : entryId,
        timestamp  : timestamp
    ]
    try {
        asynchttpGet("handleFullJsonResponse", params, callbackData)
    } catch (Exception e) {
        logError "(notes) Error fetching device data for ${deviceLabel}: ${e.message}"
        updateNotesStatus(deviceId, entryId, false)
    }
}

// Step 2: validate the response, append the note entry, and POST all device fields back
void handleFullJsonResponse(resp, data) {
    String deviceId = data.deviceId
    long entryId = data.entryId as long

    if (resp.hasError()) {
        logWarn "(notes) Error fetching device data for ${data.deviceLabel}: ${resp.getErrorMessage()} — replacement recorded in app history"
        updateNotesStatus(deviceId, entryId, false)
        return
    }
    if (resp.status != 200) {
        logWarn "(notes) HTTP ${resp.status} fetching device data for ${data.deviceLabel} — replacement recorded in app history"
        updateNotesStatus(deviceId, entryId, false)
        return
    }

    try {
        Map json = resp.json
        Map device = json.device

        // Guard: if required fields are missing the /device/fullJson contract has changed.
        // Skip the POST rather than send a malformed request.
        List<String> missing = REQUIRED_DEVICE_FIELDS.findAll { device[it] == null }
        if (!missing.isEmpty()) {
            logWarn "(notes) /device/fullJson missing expected fields: ${missing.join(', ')} — Hubitat firmware may have changed the API. Notes update skipped; replacement is recorded in app history."
            updateNotesStatus(deviceId, entryId, false)
            return
        }

        // Use the timestamp generated in batteryHandler so the note entry matches what's
        // stored in state.replacementHistory exactly.
        String newEntry = "[${data.timestamp}] Battery replaced: ${data.oldLevel}% -> ${data.newLevel}%"
        String existingNotes = ((device.notes ?: "") as String).trim()
        String updatedNotes = existingNotes ? "${newEntry}\n${existingNotes}" : newEntry

        // /device/update expects selected dashboard IDs as a comma-separated string
        List dashboards = (json.dashboards ?: []) as List
        String dashboardIds = dashboards.findAll { it.selected }.collect { it.id.toString() }.join(",")

        // Echo all device fields back; only notes changes.
        // Booleans must be "on" (true) or "false" (false) — standard HTML checkbox encoding.
        Map postFields = [
            id                    : device.id.toString(),
            version               : device.version.toString(),
            name                  : (device.name ?: "") as String,
            label                 : (device.label ?: "") as String,
            zigbeeId              : (device.zigbeeId ?: "") as String,
            maxEvents             : device.maxEvents.toString(),
            maxStates             : device.maxStates.toString(),
            spammyThreshold       : device.spammyThreshold.toString(),
            deviceNetworkId       : (device.deviceNetworkId ?: "") as String,
            deviceTypeId          : device.deviceTypeId.toString(),
            deviceTypeReadableType: (device.deviceTypeReadableType ?: "") as String,
            roomId                : (device.roomId ?: 0).toString(),
            meshEnabled           : device.meshEnabled ? "on" : "false",
            retryEnabled          : device.retryEnabled ? "on" : "false",
            meshFullSync          : device.meshFullSync ? "on" : "false",
            homeKitEnabled        : (json.homeKitEnabled ?: false) ? "on" : "false",
            locationId            : device.locationId.toString(),
            hubId                 : device.hubId.toString(),
            groupId               : (device.groupId ?: 0).toString(),
            dashboardIds          : dashboardIds,
            defaultIcon           : (device.defaultIcon ?: "") as String,
            tags                  : (device.tags ?: "") as String,
            notes                 : updatedNotes,
            controllerType        : (device.controllerType ?: "") as String
        ]

        // Manually URL-encode the body so special characters (%, newlines, brackets, etc.)
        // in field values (especially notes) are safely transmitted.
        // requestContentType registers the correct encoder so the string is passed through as-is.
        String body = postFields.collect { k, v ->
            URLEncoder.encode(k as String, "UTF-8") + "=" + URLEncoder.encode(v as String, "UTF-8")
        }.join("&")

        Map postParams = [
            uri               : "http://127.0.0.1:8080",
            path              : "/device/update",
            requestContentType: "application/x-www-form-urlencoded",
            body              : body,
            textParser        : true   // don't try to JSON-parse the redirect response
        ]
        asynchttpPost("handleUpdateResponse", postParams, [
            deviceId   : deviceId,
            deviceLabel: data.deviceLabel,
            entryId    : entryId,
            notes      : updatedNotes
        ])
    } catch (Exception e) {
        logError "(notes) Error processing device data for ${data.deviceLabel}: ${e.message}"
        updateNotesStatus(deviceId, entryId, false)
    }
}

// Labels and driver values reach the admin page as HTML; escape them before they are interpolated.
private static String escapeHtml(Object v) {
    return (v == null ? "" : v.toString()).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace('"', "&quot;").replace("'", "&#39;")
}

// True when the notes-update reply body reports success.
static boolean notesUpdateSucceeded(String body) {
    return body != null && (body =~ /"status"\s*:\s*"success"/).find()
}

// Step 3: confirm the update succeeded and stamp the history entry.
// POST /device/update answers 200 {"status":"success"} (no redirect), or 200 {"status":"failure"} when it
// refuses the save and changes nothing. A 302 is still accepted as done.
void handleUpdateResponse(resp, data) {
    int status = resp.getStatus()
    if (resp.hasError() && status != 302) {
        updateNotesStatus(data.deviceId, data.entryId as long, false)
        logWarn "(notes) Failed to update device notes for ${data.deviceLabel}: HTTP ${status}: ${resp.getErrorMessage()} — replacement is recorded in app history"
        // Log response body at debug level to aid diagnosis of future API changes
        String responseBody = null
        try { responseBody = resp.getErrorData()?.toString() } catch (Exception ignored) { }
        if (responseBody) logNet "(notes) Response body: ${responseBody}"
        return
    }
    if (status != 200 && status != 302) {
        updateNotesStatus(data.deviceId, data.entryId as long, false)
        logWarn "(notes) Failed to update device notes for ${data.deviceLabel}: HTTP ${status} — replacement is recorded in app history"
        return
    }
    if (status == 200) {
        String body = null
        try { body = resp.getData()?.toString() } catch (Exception ignored) { }
        if (!notesUpdateSucceeded(body)) {
            updateNotesStatus(data.deviceId, data.entryId as long, false)
            logWarn "(notes) The hub did not accept the notes update for ${data.deviceLabel}: ${body?.take(200)} — replacement is recorded in app history"
            return
        }
    }
    updateNotesStatus(data.deviceId, data.entryId as long, true)
    logInfo "Battery replacement logged to device notes for ${data.deviceLabel}"
    logDebug "Notes: ${data.notes}"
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
