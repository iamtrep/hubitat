// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/**
 * Log Monitor — Hub Log Monitoring App
 *
 * Creates bridge child devices for WebSocket connectivity to one or more
 * hub logsockets. Supports multiple independent filter configurations,
 * each with its own output actions (notification, log file, HTTP POST).
 */

import com.hubitat.app.ChildDeviceWrapper
import groovy.transform.CompileStatic
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Matcher
import java.util.regex.Pattern

@Field static final String CODE_VERSION = "1.5.0"
@Field static final int MAX_BRIDGES = 5
@Field static final int MAX_FILTERS = 10
@Field static final int MAX_DEDUPE_HISTORY = 100
@Field static final int HTTP_MAX_BACKOFF_MIN = 60
@Field static final List<Integer> HTTP_STOP_STATUSES = [401, 403, 404, 410]

// Per-filter dedupe window and per-minute count, keyed by filterKey() (app id + filter id).
// They only matter within a dedupe window or a minute, so losing them on a push or reboot
// costs nothing, and keeping them in state.filters rewrote it on every matching log line.
@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, Long>> RECENT_EVENTS = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, AtomicInteger> EVENTS_THIS_MINUTE = new ConcurrentHashMap<>()
// Decrypted POST URLs, kept in memory only: a webhook URL usually embeds its key, and decrypt()
// costs 350-830 ms. Keyed "<app id>:<ciphertext>", value [ciphertext, plaintext], the layout of
// shared/secret-store-app.groovy, whose forgetSecrets() empties it.
@Field static final ConcurrentHashMap<String, List<String>> SECRET_CACHE = new ConcurrentHashMap<>()
// Registered names, longest first, for aliasNames(). Keyed by app id; rebuilt when the
// number of names in state.nameAliases changes, and dropped when names are removed.
@Field static final ConcurrentHashMap<String, List<String>> NAME_ORDER = new ConcurrentHashMap<>()

// Bridges call processLogEntry concurrently, and the app is not singleThreaded: every bridge would
// wait behind the slowest log line. Matching, dedupe and rate limits are safe to run concurrently;
// everything that changes state or a file goes in WORK and one thread at a time does it (drain()).
// RUNTIME holds that thread's copies of the match counts, name aliases and POST backoff, and state
// holds snapshots of them. All keyed by app id.
@Field static final ConcurrentHashMap<String, ConcurrentLinkedQueue<Map>> WORK = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, Boolean> DRAINING = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, Map> RUNTIME = new ConcurrentHashMap<>()
// The code version each instance has checked since the last push, so one log line runs checkVersion().
@Field static final ConcurrentHashMap<String, String> VERSION_CHECKED = new ConcurrentHashMap<>()
@Field static final int MAX_WORK_PER_PASS = 200
// The drainer is whichever thread called drain(): a bridge's scheduled drain, a POST callback, a page.
// Past this it stops and a scheduled drainLater() takes the rest, so no shared worker is held long.
@Field static final long DRAIN_BUDGET_MS = 1000L
@Field static final long DRAIN_HANDOFF_MS = 200L
// WORK holds matched lines only, at most MAX_MATCH_ITEMS per app (WORK_SIZE counts them: a queue's size() walks
// it); a line past the cap is dropped and counted (e.workDropped, b:<dni>:workDropped, f:<id>:workDropped).
@Field static final int MAX_MATCH_ITEMS = 2000
@Field static final ConcurrentHashMap<String, AtomicInteger> WORK_SIZE = new ConcurrentHashMap<>()
// Control work, merged so it can't pile up: tick, clearAliases (true), prune (the latest set to keep),
// peers|<dni> ([peers: map or null]), post|<url> (results merged by mergePostResult).
@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> CONTROL = new ConcurrentHashMap<>()
// Parts of the alias list's daily read: three a read, one a Done; the cap guards a bug.
@Field static final ConcurrentHashMap<String, ConcurrentLinkedQueue<Map>> NAMES_WORK = new ConcurrentHashMap<>()
@Field static final int MAX_NAMES_WORK = 16
// Last warn about a filter whose stored pattern no longer compiles, keyed "appId:filterId".
// Loss costs one extra warn.
@Field static final ConcurrentHashMap<String, Long> PATTERN_WARNED = new ConcurrentHashMap<>()
@Field static final long PATTERN_WARN_INTERVAL_MS = 3600000L
// Lines a filter matched but kept from its outputs by dedupe or the per-minute limit, keyed
// "appId:filterId". In memory, like the match counts.
// Line accounting, per app: counter name -> count (see accountingBalances for the names). Longs, merged:
// the sandbox refuses AtomicLong. Loaded from the drain's save on first use; COUNTS_SINCE is when they started.
@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, Long>> COUNTS = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, Long> COUNTS_SINCE = new ConcurrentHashMap<>()
// Last warn about a failed notification or file write, keyed "appId:what".
@Field static final ConcurrentHashMap<String, Long> LOSS_WARNED = new ConcurrentHashMap<>()
// Parsed filter id lists, keyed by their text; old texts stay until a code update, so the size is capped.
@Field static final ConcurrentHashMap<String, Set<String>> ID_SETS = new ConcurrentHashMap<>()
@Field static final int MAX_ID_SETS = 100
// Compiled include and exclude patterns, keyed by their text; capped the same way.
@Field static final ConcurrentHashMap<String, Pattern> PATTERNS = new ConcurrentHashMap<>()
@Field static final int MAX_PATTERNS = 100
// Filters whose patterns took SLOW_MATCH_MS or more on one line, keyed "appId:filterId":
// [patterns:, ms:, at:, timeouts:]. Such a filter is then matched with a time limit per line.
// In memory: after a reboot or code update the first slow line finds it again.
@Field static final ConcurrentHashMap<String, Map> SLOW_PATTERNS = new ConcurrentHashMap<>()
@Field static final long SLOW_MATCH_MS = 100L
@Field static final long MATCH_LIMIT_MS = 250L
@Field static final long SAVE_TEST_MS = 500L
@Field static final String REGEX_TIMEOUT = "regex time limit"
// Log Monitor instances on the hubs remote bridges read, and the devices they notify through, by
// app id: bridge DNI -> [apps: Set, notifiers: Set]. Loaded from atomicState.bridgePeers.
@Field static final ConcurrentHashMap<String, Map> PEERS = new ConcurrentHashMap<>()

definition(
    name: "Log Monitor",
    namespace: "iamtrep",
    author: "pj",
    description: "Monitor hub logs with multiple filters and output actions",
    menu: "Apps", // new in platform 2.5.0
    category: "Utility",
    singleInstance: true,
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/apps/LogMonitor/LogMonitor.groovy",
    documentationLink: "https://github.com/iamtrep/hubitat/tree/main/apps/LogMonitor",
    iconUrl: "",
    iconX2Url: ""
)

preferences {
    page(name: "mainPage")
    page(name: "bridgePage")
    page(name: "deleteBridgePage")
    page(name: "filterPage")
    page(name: "deleteFilterPage")
}

// ============================================================================
// Pages
// ============================================================================

// The hub can pass the parameters of the last link followed (a delete link's filterId) when it draws
// this page next; without a Map parameter that render fails.
Map mainPage(Map params = null) {
    savePendingBridge()
    savePendingFilter()

    String filterError = state.filterError as String
    state.remove("filterError")

    dynamicPage(name: "mainPage", install: true, uninstall: true) {
        if (filterError) {
            section {
                paragraph "<b style='color:#b00020'>${filterError}</b>"
            }
        }
        section("Bridges") {
            List<Map> bridges = state.bridges ?: []
            if (bridges.size() == 0) {
                paragraph "<i>No bridges configured. A local bridge will be created on install.</i>"
            } else {
                bridges.eachWithIndex { Map br, int i ->
                    ChildDeviceWrapper dev = getChildDevice(br.dni as String)
                    String status = dev?.currentValue("connectionStatus") ?: "unknown"
                    String ip = br.hubAddress ?: "local"
                    long received = dev?.getLogsReceivedCount() ?: 0
                    long dropped = dev?.getLogsDroppedCount() ?: 0
                    String droppedNote = dropped > 0 ? ", <b>bridge dropped ${dropped} lines</b>" : ""
                    String gaps = [bridgeLoginNote(dev), bridgeGapNote(dev)].findAll().join(", ")
                    href(name: "editBridge${i}", page: "bridgePage",
                        title: "<b>${br.label}</b>",
                        description: "${ip} — <b>${status}</b> (${received} logs${droppedNote})${gaps ? '\n' + gaps : ''}",
                        params: [bridgeDni: br.dni])
                }
            }
            input name: "bridgeNotifyDevices", type: "capability.notification", multiple: true, required: false,
                title: "Notify when a bridge's hub login is rejected",
                description: "Sent when it starts, once a day while it lasts, and when the login works again"
            if (bridges.size() < MAX_BRIDGES) {
                href(name: "addBridge", page: "bridgePage",
                    title: "Add Bridge",
                    description: "Connect to another hub's logsocket",
                    params: [bridgeIndex: -1])
            }
        }
        section("Filters") {
            List<Map> filters = state.filters ?: []
            List<Map> bridges = state.bridges ?: []
            if (filters.size() == 0) {
                paragraph "<i>No filters configured yet.</i>"
            } else {
                filters.eachWithIndex { Map filter, int i ->
                    String levels = (filter.levels ?: []).join(", ")
                    String types = buildTypesSummary(filter)
                    String outputs = buildOutputsSummary(filter)
                    String source = filter.bridgeDni ? bridgeLabelForDni(filter.bridgeDni) : "all bridges"
                    if (missingBridge(bridges, filter)) source = "<b>bridge ${filter.bridgeDni} was deleted; this filter matches nothing until another source is chosen</b>"
                    String losses = filterLosses(filter)
                    href(name: "editFilter${i}", page: "filterPage",
                        title: "<b>${filter.label ?: "Filter ${i + 1}"}</b>",
                        description: "${source} | ${types} | ${levels}\n${outputs}${losses ? '\n' + losses : ''}",
                        params: [filterId: filter.id])
                    href(name: "deleteFilter${i}", page: "deleteFilterPage",
                        title: "Delete ${filter.label ?: "Filter ${i + 1}"}",
                        description: "",
                        params: [filterId: filter.id])
                }
            }
            List<String> fileLosses = fileLossText()
            if (fileLosses) paragraph fileLosses.join("<br>")
            if (filters.size() < MAX_FILTERS) {
                href(name: "addFilter", page: "filterPage",
                    title: "Add New Filter",
                    description: "Create a new log filter",
                    params: [filterIndex: -1])
            }
        }
        section("Line accounting", hideable: true, hidden: true) {
            paragraph accountingText()
            input name: "resetCounts", type: "button", title: "Reset counts"
        }
        section("Notifications") {
            input name: "notifyBudget", type: "number",
                title: "Most notifications per hour, all filters together (0 = no limit)",
                description: "Past it, notifications are held and sent as one summary per filter every 15 minutes",
                defaultValue: DEFAULT_NOTIFY_BUDGET, range: "0..1000"
            List<String> open = openIncidentLines((drainStateLoad(atomicState.drainState as Map, [incidents: atomicState.incidents]).incidents ?: [:]) as Map, (state.filters ?: []) as List<Map>)
            if (open) paragraph "<b>Repeating now</b><br>" + open.join("<br>")
        }
        section("Log files") {
            input name: "logFileMaxKb", type: "number",
                title: "Largest log file (KB)",
                description: "Past it, the oldest rows go. Every new row rewrites the whole file, which takes longer as it grows",
                defaultValue: DEFAULT_LOG_FILE_KB, range: "16..4096"
        }
        section("Logging") {
            input name: "encryptSecrets", type: "bool", title: "Store the POST URLs encrypted",
                description: encryptSecretsHelp(), defaultValue: true
            input name: "txtEnable", type: "bool",
                title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool",
                title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (debugEnable) {
                input name: "traceEnable", type: "bool",
                    title: "Enable trace logging", defaultValue: false
            }
        }
        section {
            paragraph "Version ${CODE_VERSION}"
        }
    }
}

// --- Bridge page ---

Map bridgePage(Map params) {
    if (state.editingBridgeIndex == null) {
        List<Map> bridges = state.bridges ?: []
        int idx = editLinkIndex(bridges, "dni", params?.bridgeDni, params?.bridgeIndex)
        state.editingBridgeIndex = idx
        Map br = (idx >= 0 && idx < bridges.size()) ? bridges[idx] : [:]
        // The edit is named by the bridge's DNI: a list changed in another tab must not move it to another bridge.
        if (br.dni) state.editingBridgeDni = br.dni
        else state.remove("editingBridgeDni")
        app.updateSetting("bLabel", [type: "text", value: br.label ?: ""])
        app.updateSetting("bHubAddress", [type: "text", value: br.hubAddress ?: ""])
    }

    int idx = state.editingBridgeIndex as int
    boolean isNew = (idx == -1)

    dynamicPage(name: "bridgePage", title: isNew ? "New Bridge" : "Edit Bridge", install: false, uninstall: false, nextPage: "mainPage") {
        section("Bridge Settings") {
            input name: "bLabel", type: "text", title: "Bridge name", required: true,
                description: "e.g., home, lab, cottage"
            input name: "bHubAddress", type: "text", title: "Hub IP address (leave blank for local hub)",
                required: false, description: "e.g., 192.0.2.10"
        }
        if (!isNew) {
            List<Map> bridges = state.bridges ?: []
            Map br = bridges.find { it.dni == state.editingBridgeDni }
            ChildDeviceWrapper dev = getChildDevice(br?.dni as String)
            if (dev) {
                section("Status") {
                    String status = dev.currentValue("connectionStatus") ?: "unknown"
                    paragraph "Connection: <b>${status}</b>"
                    paragraph "<a href='/device/edit/${dev.id}' target='_blank'>Open bridge device</a>"
                }
            }
            section {
                href(name: "deleteBridge", page: "deleteBridgePage",
                    title: "Delete this bridge",
                    description: "Remove bridge and its device",
                    params: [bridgeDni: br?.dni])
            }
        }
    }
}

// The page is rendered again on a reload, so the bridge is named by its DNI, not its place
// in the list: a second render finds nothing to delete instead of deleting the next bridge.
Map deleteBridgePage(Map params) {
    List<Map> bridges = state.bridges ?: []
    int idx = bridges.findIndexOf { it.dni == params?.bridgeDni }
    String label = null
    List<String> orphans = []

    if (idx >= 0) {
        Map br = bridges[idx]
        label = br.label ?: "Bridge ${idx}"
        try {
            deleteChildDevice(br.dni)
        } catch (Exception e) {
            logDebug "Error deleting bridge device: ${e.message}"
        }
        bridges.remove(idx)
        state.bridges = bridges
        queueWork([kind: "peers", dni: br.dni, peers: null])
        drain()
        orphans = ((state.filters ?: []) as List<Map>).findAll { it.bridgeDni == br.dni }.collect { it.label as String }
    }

    state.remove("editingBridgeIndex")
    state.remove("editingBridgeDni")
    clearBridgeSettings()

    dynamicPage(name: "deleteBridgePage", title: "Bridge Deleted", install: false, uninstall: false, nextPage: "mainPage") {
        section {
            paragraph label ? "<b>${label}</b> has been deleted." : "This bridge was already deleted."
            if (orphans) paragraph "<b>These filters read only from it and now match nothing until another source is chosen:</b> ${orphans.join(', ')}"
        }
    }
}

// --- Filter page ---

Map filterPage(Map params) {
    if (state.editingFilterIndex == null) {
        List<Map> filters = state.filters ?: []
        int idx = editLinkIndex(filters, "id", params?.filterId, params?.filterIndex)
        state.editingFilterIndex = idx
        Map filter = (idx >= 0 && idx < filters.size()) ? filters[idx] : [:]
        // A new filter takes its id now: its notification devices are saved under it before the filter is.
        state.editingFilterId = filter.id != null ? filter.id : nextFilterId(filters)
        populateSettingsFromFilter(filter)
    }

    int openedAt = state.editingFilterIndex as int
    if (state.editingFilterId == null) {
        // An edit that was open across the 1.3.2 update.
        List<Map> filters = state.filters ?: []
        state.editingFilterId = openedAt >= 0 && openedAt < filters.size() && filters[openedAt].id != null ? filters[openedAt].id : nextFilterId(filters)
    }
    boolean isNew = (openedAt == -1)
    // Found by its id on every render: a list changed in another tab must not move the edit to another filter.
    int idx = isNew ? -1 : ((state.filters ?: []) as List<Map>).findIndexOf { it.id?.toString() == state.editingFilterId.toString() }
    String pageTitle = isNew ? "New Filter" : "Edit Filter"

    // Build bridge options for source selector
    List<Map> bridges = state.bridges ?: []
    Map bridgeOptions = ["": "All bridges"]
    bridges.each { Map br ->
        String ip = br.hubAddress ?: "local"
        bridgeOptions[br.dni] = "${br.label} (${ip})"
    }
    String chosen = settings.fBridgeDni as String
    boolean gone = chosen && !bridgeOptions.containsKey(chosen)
    if (gone) bridgeOptions[chosen] = "${chosen} (deleted; this filter matches nothing)".toString()

    dynamicPage(name: "filterPage", title: pageTitle, install: false, uninstall: false, nextPage: "mainPage") {
        section("Filter Settings") {
            input name: "fLabel", type: "text", title: "Filter name", required: true
            if (bridges.size() > 1 || gone) {
                input name: "fBridgeDni", type: "enum", title: "Source bridge",
                    options: bridgeOptions, defaultValue: "", required: false
            }
        }
        section("Log Types") {
            input name: "fMonitorDev", type: "bool", title: "Device logs", defaultValue: true
            input name: "fMonitorApp", type: "bool", title: "App logs", defaultValue: true
            input name: "fMonitorSys", type: "bool", title: "System logs", defaultValue: true
        }
        section("Log Levels") {
            input name: "fLevels", type: "enum",
                title: "Levels to monitor",
                options: ["trace", "debug", "info", "warn", "error"],
                multiple: true, required: true, defaultValue: ["error"]
        }
        section("ID Filters (optional)") {
            input name: "fDeviceIds", type: "text",
                title: "Device IDs (comma-separated)", required: false,
                description: "e.g., 123,456,789"
            input name: "fAppIds", type: "text",
                title: "App IDs (comma-separated)", required: false,
                description: "e.g., 42,87,154"
            input name: "fExcludeDeviceIds", type: "text",
                title: "Exclude device IDs (comma-separated)", required: false,
                description: "Lines from these devices never match, even if listed above"
            input name: "fExcludeAppIds", type: "text",
                title: "Exclude app IDs (comma-separated)", required: false,
                description: "Lines from these apps never match, even if listed above"
        }
        section("Pattern Filters (optional)") {
            input name: "fIncludePattern", type: "text",
                title: "Include pattern (regex)", required: false,
                description: "e.g., (?i)offline|battery|failed"
            input name: "fExcludePattern", type: "text",
                title: "Exclude pattern (regex)", required: false,
                description: "e.g., (?i)heartbeat|poll"
            input name: "fExcludeNames", type: "text",
                title: "Exclude device and app names (regex)", required: false,
                description: "e.g., (?i)^test; lines whose device or app name matches are dropped, whatever the message"
        }
        section("Rate Limiting") {
            input name: "fDedupeWindow", type: "number",
                title: "Dedupe window (seconds)", defaultValue: 5, range: "0..300"
            input name: "fMaxPerMinute", type: "number",
                title: "Max events per minute (0 = no limit)", defaultValue: 30, range: "0..60",
                description: "With no limit, a storm reaches the file and POST outputs in full"
        }
        section("Output: Notification") {
            input name: "fOutputNotify", type: "bool",
                title: "Send to notification device(s)", defaultValue: false,
                submitOnChange: true
            if (settings.fOutputNotify) {
                input name: notifyKey(state.editingFilterId), type: "capability.notification",
                    title: "Notification devices", multiple: true, required: true
                paragraph "A line that keeps coming back is one incident: the first one is sent, repeats are counted, and a reminder with the count is sent when a repeat arrives after the reminder delay, which doubles after each reminder, up to 24 hours. When the repeats stop, a last notice gives the count. File and POST outputs still get every line."
                input name: "fRemindAfter", type: "number",
                    title: "First reminder after (minutes; 0 sends every repeat)", defaultValue: 60, range: "0..1440"
                input name: "fCloseAfter", type: "number",
                    title: "Incident ends after this many minutes without a repeat", defaultValue: 30, range: "5..1440"
            }
        }
        section("Output: Log File") {
            input name: "fOutputLog", type: "bool",
                title: "Append to hub log file", defaultValue: false,
                submitOnChange: true
            if (settings.fOutputLog) {
                input name: "fLogFile", type: "text",
                    title: "File name", required: true,
                    description: "e.g., logmonitor.csv"
            }
        }
        section("Output: HTTP POST") {
            input name: "fOutputHttp", type: "bool",
                title: "POST to URL", defaultValue: false,
                submitOnChange: true
            if (settings.fOutputHttp) {
                List<Map> saved = state.filters ?: []
                boolean stored = idx >= 0 && idx < saved.size() && (saved[idx].httpUrlEnc || saved[idx].httpUrl)
                input name: "fHttpUrl", type: "text",
                    title: stored ? "URL (stored: ${saved[idx].httpUrlShown ?: 'encrypted'}; enter only to change it)" : "URL", required: !stored,
                    description: "e.g., https://example.com/webhook"
            }
        }
        section("Privacy") {
            paragraph "Passwords, tokens, keys and webhook keys in a log line are always masked, in every output and in this app's own logs."
            input name: "fHidePrivate", type: "bool",
                title: "Hide private details: replace device, app, room and hub names with aliases, and mask IP and MAC addresses, emails, phone numbers, coordinates and serial numbers",
                defaultValue: false
        }
        if (!isNew) {
            section {
                List<Map> filters = state.filters ?: []
                paragraph matchedText(idx >= 0 && idx < filters.size() ? filters[idx] : null)
                href(name: "deleteFilter", page: "deleteFilterPage",
                    title: "Delete this filter",
                    description: "Remove this filter permanently",
                    params: [filterId: state.editingFilterId])
            }
        }
    }
}

// Named by its id, not its place in the list, for the same reason as deleteBridgePage.
Map deleteFilterPage(Map params) {
    List<Map> filters = state.filters ?: []
    int idx = params?.filterId != null ? filters.findIndexOf { it.id?.toString() == params.filterId.toString() } : -1
    String label = null

    if (idx >= 0) {
        label = filters[idx]?.label ?: "Filter ${idx + 1}"
        clearFilterRuntime(filters[idx])
        app.removeSetting(notifyKey(filters[idx].id))
        filters.remove(idx)
        state.filters = filters
        pushWanted()
        queueWork([kind: "prune", keep: httpUrlKeys(filters)])
        drain()
    }

    state.remove("editingFilterIndex")
    state.remove("editingFilterId")
    clearFilterSettings()

    dynamicPage(name: "deleteFilterPage", title: "Filter Deleted", install: false, uninstall: false, nextPage: "mainPage") {
        section {
            paragraph label ? "<b>${label}</b> has been deleted." : "This filter was already deleted."
        }
    }
}

// ============================================================================
// Lifecycle
// ============================================================================

void installed() {
    logDebug "installed()"
    initialize()
}

void updated() {
    logDebug "updated()"
    unsubscribe()
    // initialize() re-arms every job: the minute tick, the name reads, and drain() runs the queue.
    unschedule()
    savePendingBridge()
    savePendingFilter()
    initialize()
    if (settings.debugEnable || settings.traceEnable) runIn(1800, "logsOff")
}

void logsOff() {
    checkVersion()
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

private void initialize() {
    checkVersion(false)
    // 1.3.0 renamed enableDebug to debugEnable, the name the shared logging helpers read.
    if (settings.enableDebug != null) {
        if (settings.enableDebug) app.updateSetting("debugEnable", [value: "true", type: "bool"])
        app.removeSetting("enableDebug")
    }
    state.bridges = state.bridges ?: []
    state.filters = state.filters ?: []
    migrateFilters()

    // Create a default local bridge if none exist
    if ((state.bridges as List).size() == 0) {
        String dni = "logmon-bridge-0"
        addChildDevice("iamtrep", "Log Monitor Bridge", dni,
            [name: "Log Monitor Bridge", label: "Local Hub", isComponent: false])
        state.bridges = [[label: "Local Hub", dni: dni, hubAddress: ""]]
    }

    unschedule("resetRateLimitCounters")
    runEvery1Minute("resetRateLimitCounters")

    refreshNotifyDeviceIds()
    pushWanted()

    unschedule("seedNames")
    if ((state.filters as List).any { it.hidePrivate }) {
        runIn(5, "seedNames")
        schedule("0 ${new Random().nextInt(60)} 4 * * ?", "seedNames")
    } else {
        // The salt stays, so most aliases come back the same if a filter hides names again.
        queueWork([kind: "clearAliases"])
    }
    drain()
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

// Filters get a stable id because their in-memory dedupe and rate data must not follow a
// list index that shifts when a filter is deleted. processedEvents and eventsThisMinute
// moved out of state.filters in 1.1.6. The POST URL is kept encrypted from 1.1.9, in httpUrlEnc;
// from 1.4.0 it goes back to httpUrl, plain, while encryptSecrets is off.
private void migrateFilters() {
    List<Map> filters = state.filters ?: []
    state.remove("matchCounts")
    boolean encrypting = secretsEncrypted()
    boolean rekeyed = false
    filters.each { Map f ->
        if (f.id == null) f.id = nextFilterId(filters)
        migrateNotifyKey(f)
        // The match count is kept in memory only from 1.3.0.
        f.remove("eventsMatched")
        f.remove("processedEvents")
        f.remove("eventsThisMinute")
        if (encrypting && f.httpUrl) {
            f.httpUrlEnc = encrypt(f.httpUrl as String)
            f.remove("httpUrl")
            rekeyed = true
        } else if (!encrypting && f.httpUrlEnc) {
            String plain = filterHttpUrl(f)
            // One that can't be decrypted stays encrypted; it may be readable later
            if (plain) {
                f.httpUrl = plain
                f.remove("httpUrlEnc")
                rekeyed = true
            }
        }
        // 1.1.10 shows the URL masked; filters saved before have no masked copy yet.
        if ((f.httpUrlEnc || f.httpUrl) && !f.httpUrlShown) {
            String plain = filterHttpUrl(f)
            if (plain) f.httpUrlShown = maskUrl(plain)
        }
    }
    state.filters = filters
    // Its keys are the URLs as stored (httpUrlKey), which just changed
    if (rekeyed) state.remove("httpBackoff")
}

// A filter's notification devices are saved under its id from 1.3.2; before, under its place in the
// list, which deleting a filter shifted. Safe to run again: a copy already made is kept.
private void migrateNotifyKey(Map f) {
    String old = f.notifySettingsKey as String
    String want = notifyKey(f.id)
    if (!old || old == want) return
    List devs = (settings[old] ?: []) as List
    if (!settings[want] && devs) {
        app.updateSetting(want, [type: "capability.notification", value: devs.collect { it.id.toString() }])
    }
    if (settings[want] || !devs) app.removeSetting(old)
    f.notifySettingsKey = want
}

static String notifyKey(Object filterId) {
    return "notifyDevices_f${filterId}".toString()
}

// The item an edit link opens: by its key, so a list changed in another tab opens the right item; -1 for a
// new one. An index is read only from an add link (-1) or a link drawn before the update that named items by key.
static int editLinkIndex(List<Map> items, String field, Object key, Object index) {
    if (index != null && (index as int) == -1) return -1
    if (key != null) return items.findIndexOf { it[field]?.toString() == key.toString() }
    return index != null ? index as int : -1
}

private int nextFilterId(List<Map> filters) {
    int maxUsed = (filters.collect { it.id != null ? it.id as int : 0 }.max() ?: 0) as int
    int next = Math.max((state.nextFilterId ?: 0) as int, maxUsed) + 1
    state.nextFilterId = next
    return next
}

private String filterKey(Map filter) {
    return "${app.id}:${filter.id}"
}

private void clearFilterRuntime(Map filter) {
    String key = filterKey(filter)
    RECENT_EVENTS.remove(key)
    EVENTS_THIS_MINUTE.remove(key)
    SLOW_PATTERNS.remove(key)
    String prefix = "f:${filter.id}:".toString()
    counts().keySet().removeIf { it.startsWith(prefix) }
}

// The key of a filter's URL in the HTTP backoff: the ciphertext, or with encryptSecrets off the URL.
// encrypt() is deterministic, so filters with equal URLs share a key either way.
private static String httpUrlKey(Map f) {
    return (f.httpUrlEnc ?: f.httpUrl) as String
}

private static Set<String> httpUrlKeys(List filters) {
    return (filters ?: []).findAll { Map f -> f.outputHttp && httpUrlKey(f) }.collect { Map f -> httpUrlKey(f) } as Set
}

// IDs of every device used as a notification target, for the loop guard in
// executeOutputs. Rebuilt on updated(), and lazily if a code push (which does
// not run initialize()) left the cache empty.
private List refreshNotifyDeviceIds() {
    Set<String> notifyIds = [] as Set
    (state.filters as List ?: []).each { Map f ->
        if (f.outputNotify && f.notifySettingsKey) {
            (settings[f.notifySettingsKey as String] ?: []).each { dev ->
                if (dev?.id != null) notifyIds << dev.id.toString()
            }
        }
    }
    (settings.bridgeNotifyDevices ?: []).each { dev ->
        if (dev?.id != null) notifyIds << dev.id.toString()
    }
    List result = notifyIds as List
    state.notifyDeviceIds = result
    return result
}

private List currentNotifyDeviceIds() {
    List ids = state.notifyDeviceIds
    return ids != null ? ids : refreshNotifyDeviceIds()
}

void uninstalled() {
    logDebug "uninstalled()"
    (state.bridges ?: []).each { Map br ->
        deleteChildDevice(br.dni)   // an unknown DNI does nothing and throws nothing
    }
    forgetSecrets()
    NAME_ORDER.keySet().removeIf { it.startsWith("${app.id}:") }
    SLOW_PATTERNS.keySet().removeIf { it.startsWith("${app.id}:") }
    String k = app.id.toString()
    [COUNTS, COUNTS_SINCE, WORK, WORK_SIZE, CONTROL, NAMES_WORK, DRAINING, RUNTIME, VERSION_CHECKED, PEERS].each { Map m -> m.remove(k) }
}

// ============================================================================
// Bridge Persistence
// ============================================================================

private void savePendingBridge() {
    if (!settings.containsKey("bLabel") || !settings.bLabel) {
        // A page left without a name must not leave its index behind: the next edit link would open a new form.
        state.remove("editingBridgeIndex")
        state.remove("editingBridgeDni")
        clearBridgeSettings()
        return
    }

    int openedAt = state.editingBridgeIndex != null ? state.editingBridgeIndex as int : -1
    List<Map> bridges = state.bridges ?: []
    String label = settings.bLabel
    String hubAddress = settings.bHubAddress ?: ""
    // An edit saves to the bridge it opened, found by DNI (by place only for an edit open across the update).
    int idx = openedAt
    if (openedAt >= 0) idx = state.editingBridgeDni != null ? bridges.findIndexOf { it.dni == state.editingBridgeDni } : (openedAt < bridges.size() ? openedAt : -1)
    if (openedAt >= 0 && idx < 0) {
        state.filterError = "Bridge \"${label}\" not saved: it was deleted while its page was open".toString()
        state.remove("editingBridgeIndex")
        state.remove("editingBridgeDni")
        clearBridgeSettings()
        return
    }

    if (idx >= 0) {
        // Edit existing bridge
        Map br = bridges[idx]
        String oldAddress = br.hubAddress as String
        br.label = label
        br.hubAddress = hubAddress
        bridges[idx] = br

        // Update device label and IP setting
        ChildDeviceWrapper dev = getChildDevice(br.dni as String)
        if (dev) {
            dev.setLabel(label)
            dev.updateSetting("hubAddress", [type: "text", value: hubAddress])
            // An app's updateSetting does not run the driver's updated(), and an open socket keeps the old host.
            if (oldAddress != hubAddress) dev.reconnect()
        }
    } else {
        // New bridge. A DNI is never used twice: a filter left on a deleted bridge would read the new one.
        List<Map> filters = (state.filters ?: []) as List<Map>
        int nextIdx = Math.max((state.nextBridgeNum ?: 0) as int, bridges.size())
        String dni = "logmon-bridge-${nextIdx}"
        while (getChildDevice(dni) || bridges.any { it.dni == dni } || filters.any { it.bridgeDni == dni }) {
            nextIdx++
            dni = "logmon-bridge-${nextIdx}"
        }
        state.nextBridgeNum = nextIdx + 1

        addChildDevice("iamtrep", "Log Monitor Bridge", dni,
            [name: "Log Monitor Bridge", label: label, isComponent: false])

        // Set IP on the new device
        ChildDeviceWrapper dev = getChildDevice(dni)
        if (dev && hubAddress) {
            dev.updateSetting("hubAddress", [type: "text", value: hubAddress])
        }

        bridges.add([label: label, dni: dni, hubAddress: hubAddress])
    }

    state.bridges = bridges
    state.remove("editingBridgeIndex")
    state.remove("editingBridgeDni")
    clearBridgeSettings()
}

private void clearBridgeSettings() {
    ["bLabel", "bHubAddress"].each { app.removeSetting(it) }
}

// ============================================================================
// Filter Persistence
// ============================================================================

private void populateSettingsFromFilter(Map filter) {
    app.updateSetting("fLabel", [type: "text", value: filter.label ?: ""])
    app.updateSetting("fBridgeDni", [type: "enum", value: filter.bridgeDni ?: ""])
    app.updateSetting("fMonitorDev", [type: "bool", value: filter.monitorDev != false])
    app.updateSetting("fMonitorApp", [type: "bool", value: filter.monitorApp != false])
    app.updateSetting("fMonitorSys", [type: "bool", value: filter.monitorSys != false])
    app.updateSetting("fLevels", [type: "enum", value: filter.levels ?: ["error"]])
    app.updateSetting("fDeviceIds", [type: "text", value: filter.deviceIds ?: ""])
    app.updateSetting("fAppIds", [type: "text", value: filter.appIds ?: ""])
    app.updateSetting("fExcludeDeviceIds", [type: "text", value: filter.excludeDeviceIds ?: ""])
    app.updateSetting("fExcludeAppIds", [type: "text", value: filter.excludeAppIds ?: ""])
    app.updateSetting("fIncludePattern", [type: "text", value: filter.includePattern ?: ""])
    app.updateSetting("fExcludePattern", [type: "text", value: filter.excludePattern ?: ""])
    app.updateSetting("fExcludeNames", [type: "text", value: filter.excludeNames ?: ""])
    app.updateSetting("fDedupeWindow", [type: "number", value: filter.dedupeWindow != null ? filter.dedupeWindow : 5])
    app.updateSetting("fMaxPerMinute", [type: "number", value: filter.maxPerMinute != null ? filter.maxPerMinute : 30])
    app.updateSetting("fOutputNotify", [type: "bool", value: filter.outputNotify ?: false])
    app.updateSetting("fRemindAfter", [type: "number", value: remindMinutes(filter)])
    app.updateSetting("fCloseAfter", [type: "number", value: quietMinutes(filter)])
    app.updateSetting("fOutputLog", [type: "bool", value: filter.outputLog ?: false])
    app.updateSetting("fLogFile", [type: "text", value: filter.logFile ?: ""])
    app.updateSetting("fOutputHttp", [type: "bool", value: filter.outputHttp ?: false])
    app.updateSetting("fHidePrivate", [type: "bool", value: filter.hidePrivate ?: false])
    // The stored URL stays encrypted; an empty field on save keeps it.
    app.removeSetting("fHttpUrl")
}

private void savePendingFilter() {
    if (!settings.containsKey("fLabel") || !settings.fLabel) {
        // A page left without a name must not leave its index behind: the next edit link would open a new form.
        endFilterEdit()
        return
    }

    int openedAt = state.editingFilterIndex != null ? state.editingFilterIndex as int : -1
    List<Map> filters = state.filters ?: []
    // An edit saves to the filter it opened, found by id: a list changed in another tab must not move it.
    int idx = openedAt >= 0 ? filters.findIndexOf { it.id?.toString() == state.editingFilterId?.toString() } : -1
    if (openedAt >= 0 && idx < 0) {
        state.filterError = "Filter \"${settings.fLabel}\" not saved: it was deleted while its page was open".toString()
        endFilterEdit()
        return
    }
    boolean editing = idx >= 0
    Object fid = editing && filters[idx].id != null ? filters[idx].id :
        (state.editingFilterId != null ? state.editingFilterId : nextFilterId(filters))

    Map filter = buildFilterFromSettings(fid)
    // A pattern that does not compile would end the filter loop for every entry. Keep the old one.
    // A new filter with a refused pattern is not saved: an empty include pattern would match every line.
    boolean isNewFilter = !editing
    List<String> refused = []
    ["includePattern": "Include", "excludePattern": "Exclude", "excludeNames": "Exclude names"].each { String key, String what ->
        String old = isNewFilter ? "" : (filters[idx][key] ?: "")
        String err = patternError(filter[key] as String)
        // Only a changed pattern is timed: one saved before this check keeps working as it did.
        if (!err && filter[key] != old) err = slowPatternError(filter[key] as String)
        if (err) {
            filter[key] = old
            refused << "${what} pattern refused (${err})".toString()
        }
    }
    if (refused && isNewFilter) {
        state.filterError = "Filter \"${filter.label}\" not saved: ${refused.join('; ')}".toString()
        endFilterEdit()
        return
    }
    if (refused) state.filterError = "Filter \"${filter.label}\": ${refused.join('; ')}; the previous pattern was kept".toString()
    if (settings.fHttpUrl) {
        if (secretsEncrypted()) filter.httpUrlEnc = encrypt(settings.fHttpUrl as String)
        else filter.httpUrl = settings.fHttpUrl as String
        filter.httpUrlShown = maskUrl(settings.fHttpUrl as String)
    } else if (idx >= 0 && idx < filters.size() && httpUrlKey(filters[idx])) {
        ["httpUrlEnc", "httpUrl", "httpUrlShown"].each { String k -> if (filters[idx][k]) filter[k] = filters[idx][k] }
    }

    filter.id = fid
    if (editing) filters[idx] = filter
    else filters.add(filter)
    // Saving the filter gives its patterns a fresh start without the time limit.
    SLOW_PATTERNS.remove(filterKey(filter))

    state.filters = filters
    pushWanted()
    // Saving a filter retries its URL now; drop backoff for URLs no filter uses any more.
    Set<String> urls = httpUrlKeys(filters)
    if (httpUrlKey(filter)) urls.remove(httpUrlKey(filter))
    queueWork([kind: "prune", keep: urls])
    endFilterEdit()
}

// Ends an edit of the filter page. A new filter that was not saved leaves no notification devices behind.
private void endFilterEdit() {
    Object fid = state.editingFilterId
    if (fid != null && !((state.filters ?: []) as List<Map>).any { it.id?.toString() == fid.toString() }) {
        app.removeSetting(notifyKey(fid))
    }
    state.remove("editingFilterIndex")
    state.remove("editingFilterId")
    clearFilterSettings()
}

private Map buildFilterFromSettings(Object filterId) {
    return [
        label:              settings.fLabel,
        bridgeDni:          settings.fBridgeDni ?: "",
        monitorDev:         settings.fMonitorDev != false,
        monitorApp:         settings.fMonitorApp != false,
        monitorSys:         settings.fMonitorSys != false,
        levels:             settings.fLevels ?: ["error"],
        deviceIds:          settings.fDeviceIds ?: "",
        appIds:             settings.fAppIds ?: "",
        excludeDeviceIds:   settings.fExcludeDeviceIds ?: "",
        excludeAppIds:      settings.fExcludeAppIds ?: "",
        includePattern:     settings.fIncludePattern ?: "",
        excludePattern:     settings.fExcludePattern ?: "",
        excludeNames:       settings.fExcludeNames ?: "",
        dedupeWindow:       settings.fDedupeWindow != null ? settings.fDedupeWindow as int : 5,
        maxPerMinute:       settings.fMaxPerMinute != null ? settings.fMaxPerMinute as int : 30,
        outputNotify:       settings.fOutputNotify ?: false,
        notifySettingsKey:  notifyKey(filterId),
        remindAfter:        settings.fRemindAfter != null ? settings.fRemindAfter as int : 60,
        closeAfter:         settings.fCloseAfter != null ? settings.fCloseAfter as int : 30,
        outputLog:          settings.fOutputLog ?: false,
        logFile:            settings.fLogFile ?: "",
        outputHttp:         settings.fOutputHttp ?: false,
        hidePrivate:        settings.fHidePrivate ?: false
    ]
}

private void clearFilterSettings() {
    ["fLabel", "fBridgeDni", "fMonitorDev", "fMonitorApp", "fMonitorSys", "fLevels",
     "fDeviceIds", "fAppIds", "fExcludeDeviceIds", "fExcludeAppIds", "fIncludePattern", "fExcludePattern", "fExcludeNames",
     "fDedupeWindow", "fMaxPerMinute", "fOutputNotify", "fRemindAfter", "fCloseAfter",
     "fOutputLog", "fLogFile", "fOutputHttp", "fHttpUrl", "fHidePrivate"].each {
        app.removeSetting(it)
    }
}

// ============================================================================
// Log Entry Processing (called by bridge driver via parent.processLogEntry)
// ============================================================================

// The "type/level" pairs the filters that read from this bridge can match, for the bridge's
// cheap pre-filter: it drops other frames before parsing them. Only these two fields are
// considered; ids and patterns are still checked in matchesFilter().
List<String> bridgeWanted(String bridgeDni) {
    return wantedPairs((state.filters ?: []) as List<Map>, bridgeDni)
}

static List<String> wantedPairs(List<Map> filters, String bridgeDni) {
    Set<String> pairs = new LinkedHashSet<String>()
    for (Map f : filters) {
        String fb = f.bridgeDni as String
        if (fb && fb != bridgeDni) continue
        List<String> types = []
        if (f.monitorDev as boolean) types << "dev"
        if (f.monitorApp as boolean) types << "app"
        if (f.monitorSys as boolean) types << "sys"
        for (String t : types) for (String l : ((f.levels ?: []) as List<String>)) pairs << (t + "/" + l)
    }
    return pairs as List<String>
}

// Tells each bridge its wanted set again. Called wherever the filters change.
private void pushWanted() {
    ((state.bridges ?: []) as List<Map>).each { Map br ->
        try {
            getChildDevice(br.dni as String)?.setWanted(bridgeWanted(br.dni as String))
        } catch (Exception e) {
            logDebug "Could not update bridge ${br.dni}: ${e.message}"
        }
    }
}

// Called by a bridge (not a command) with the Log Monitor instances on the hub it reads and the devices
// they notify through: [apps: ids, notifiers: ids], both empty for the local hub. See notifyLoopLine.
// Called by a bridge when its hub login is rejected (first, then daily) and when it works again. The
// notice goes out on the drain thread, as every output does.
void bridgeLoginNotice(String bridgeDni, Map n) {
    queueWork([kind: "bridgeNotice", dni: bridgeDni, notice: [kind: n?.kind, host: n?.host, since: n?.since]])
    drain()
}

void setBridgePeers(String bridgeDni, Map peers) {
    Map v = [apps: ((peers?.apps ?: []) as List).collect { it.toString() }.sort(),
             notifiers: ((peers?.notifiers ?: []) as List).collect { it.toString() }.sort()]
    if (((atomicState.bridgePeers ?: [:]) as Map)[bridgeDni] == v) return
    logDebug "Bridge ${bridgeLabelForDni(bridgeDni)}: ${v.apps.size()} Log Monitor and ${v.notifiers.size()} notification device ids on its hub"
    // atomicState is written on the drain thread only, so two executions never write it at once.
    queueWork([kind: "peers", dni: bridgeDni, peers: v])
    drain()
}

private Map peersFor(String bridgeDni) {
    String k = app.id.toString()
    Map m = PEERS.get(k)
    if (m == null) {
        m = [:]
        ((atomicState.bridgePeers ?: [:]) as Map).each { dni, Map v ->
            m[dni as String] = [apps: ((v.apps ?: []) as List) as Set, notifiers: ((v.notifiers ?: []) as List) as Set]
        }
        PEERS.put(k, m)
    }
    return m[bridgeDni] as Map
}

void processLogEntry(String bridgeDni, Map logEntry) {
    if (state.version != CODE_VERSION && VERSION_CHECKED.put(app.id.toString(), CODE_VERSION) != CODE_VERSION) {
        migrateFilters()   // before the re-init, so this and the next lines see migrated filters
        checkVersion()
    }
    // Loop guard: own app lines, and a peer hub's Log Monitor lines. Ids repeat across hubs, so which
    // ids count depends on whether the bridge reads this hub.
    count("e.admitted")
    if (logEntry.type == "app") {
        boolean local = isLocalBridge((state.bridges ?: []) as List<Map>, bridgeDni, location.hub.localIP as String)
        if (ownAppLine(logEntry, local, app.id.toString(), local ? null : peersFor(bridgeDni))) {
            count("e.ownLine")
            return
        }
    }

    List<Map> filters = state.filters
    if (!filters) {
        count("e.noFilters")
        return
    }

    List filterIds = []
    List limitedIds = []
    for (Map filter : filters) {
        // Check bridge source filter
        String f = "f:${filter.id}:".toString()
        count(f + "seen")
        String filterBridge = filter.bridgeDni as String
        if (filterBridge && filterBridge != bridgeDni) {
            count(f + "otherBridge")
            continue
        }
        boolean matched
        String key = filterKey(filter)
        Map slow = SLOW_PATTERNS.get(key)
        if (slow != null && slow.patterns != patternsOf(filter)) { SLOW_PATTERNS.remove(key); slow = null }
        long started = now()
        try {
            matched = matchesFilter(logEntry, filter, slow != null ? { String m -> timedChars(m, now() + MATCH_LIMIT_MS) } : null)
        } catch (java.util.regex.PatternSyntaxException e) {
            // Saved before patterns were checked on save. Skip this filter, not the rest of the loop.
            if (warnDue(PATTERN_WARNED, "${app.id}:${filter.id}".toString(), now(), PATTERN_WARN_INTERVAL_MS)) {
                logWarn "${filter.label}: an include or exclude pattern is not a valid regex (${e.description}); the filter is skipped until it is edited"
            }
            count(f + "patternError")
            continue
        } catch (IllegalStateException e) {
            if (e.message != REGEX_TIMEOUT) {
                matchFailed(filter, f, e)
                continue
            }
            count(f + "patternTimeout")
            slow.timeouts = ((slow.timeouts ?: 0L) as long) + 1
            if (warnDue(PATTERN_WARNED, "${app.id}:${filter.id}:limit".toString(), now(), PATTERN_WARN_INTERVAL_MS)) {
                logWarn "${filter.label}: a line took its patterns over ${MATCH_LIMIT_MS} ms and was skipped; simplify the pattern"
            }
            continue
        } catch (Exception e) {
            matchFailed(filter, f, e)
            continue
        }
        long took = now() - started
        if (slow == null && took >= SLOW_MATCH_MS && (filter.includePattern || filter.excludePattern || filter.excludeNames)) {
            // Matching runs on the bridge's thread: a slow pattern holds up every line behind it.
            SLOW_PATTERNS.put(key, [patterns: patternsOf(filter), ms: took, at: now(), timeouts: 0L])
            logWarn "${filter.label}: its patterns took ${took} ms on one line; from now on each line gets at most ${MATCH_LIMIT_MS} ms"
        }
        if (!matched) {
            count(f + "noMatch")
            continue
        }
        // A line held back by dedupe or the limit still counts in its incident, so a storm of one
        // line can't hide a new one; it goes to no other output.
        boolean held
        try {
            held = isDuplicate(logEntry, filter, bridgeDni) || isRateLimited(filter)
        } catch (Exception e) {
            matchFailed(filter, f, e)
            continue
        }
        if (held) {
            if (!limitedLineCounts(filter)) {
                count(f + "limitedDropped")
                continue
            }
            count(f + "limitedForIncident")
            limitedIds << filter.id
        } else {
            count(f + "taken")
        }
        filterIds << filter.id
    }
    if (!filterIds) {
        count("e.unmatched")
        return
    }
    if (queueWork([kind: "match", entry: logEntry, bridgeDni: bridgeDni, filterIds: filterIds, limitedIds: limitedIds, at: now()])) {
        count("e.matched")
    }
    drain()
}

// A filter whose matching threw for this line: skipped for it, counted, the other filters still run.
private void matchFailed(Map filter, String f, Exception e) {
    count(f + "failed")
    if (warnDue(PATTERN_WARNED, "${app.id}:${filter.id}:failed".toString(), now(), PATTERN_WARN_INTERVAL_MS)) {
        logWarn "${filter.label}: checking a line failed (${maskSecrets(e.message)}); the line was skipped for this filter"
    }
}

// The text, read through a wrapper that throws IllegalStateException(REGEX_TIMEOUT) once the deadline
// has passed: a regex that backtracks heavily reads the text over and over, so it stops in time. About
// 20 times slower than searching the String, so only filters found slow use it. The closures take a
// parameter: a closure without one in an "as" cast fails the code save.
private CharSequence timedChars(String s, long deadline) {
    int[] reads = new int[1]
    return [length: { x -> s.length() },
            charAt: { int i ->
                if ((++reads[0] & 1023) == 0 && now() > deadline) throw new IllegalStateException(REGEX_TIMEOUT)
                s.charAt(i)
            },
            subSequence: { int a, int b -> s.subSequence(a, b) },
            toString: { x -> s }] as CharSequence
}

// Null when the pattern finishes the test lines in time, else the reason it can't be saved.
private String slowPatternError(String text) {
    if (!text) return null
    Pattern p = compiledPattern(text)
    for (String line : patternTestLines(text)) {
        try {
            p.matcher(timedChars(line, now() + SAVE_TEST_MS)).find()
        } catch (IllegalStateException e) {
            if (e.message != REGEX_TIMEOUT) throw e
            return "it took over ${SAVE_TEST_MS} ms on a ${line.length()}-character test line; repeated .* or .*? that can cover the same text are the usual cause".toString()
        }
    }
    return null
}

// ============================================================================
// Queued work
// ============================================================================

private boolean queueWork(Map item) {
    String k = app.id.toString()
    switch (item.kind) {
        case "match":
            AtomicInteger size = WORK_SIZE.computeIfAbsent(k, { String x -> new AtomicInteger() } as java.util.function.Function)
            if (size.incrementAndGet() > MAX_MATCH_ITEMS) {
                size.decrementAndGet()
                countWorkDropped(k, item)
                return false
            }
            workQueue(k).add(item)
            return true
        case "names":
            ConcurrentLinkedQueue<Map> nq = NAMES_WORK.computeIfAbsent(k, { String x -> new ConcurrentLinkedQueue<Map>() } as java.util.function.Function)
            if (nq.size() >= MAX_NAMES_WORK) {
                logWarn "Name aliases: ${nq.size()} reads of the hub's names are already waiting; this one is skipped"
                return false
            }
            nq.add(item)
            return true
    }
    ConcurrentHashMap<String, Object> c = CONTROL.computeIfAbsent(k, { String x -> new ConcurrentHashMap<String, Object>() } as java.util.function.Function)
    switch (item.kind) {
        case "post":
            c.compute("post|${item.url ?: ''}".toString(), { String x, Object old -> mergePostResult(old as Map, item) } as java.util.function.BiFunction)
            break
        case "peers":
            c.put("peers|${item.dni}".toString(), [peers: item.peers])
            break
        case "bridgeNotice":
            c.put("bridgeNotice|${item.dni}".toString(), item.notice)   // a newer notice replaces one not yet sent
            break
        case "prune":
            c.put("prune", new HashSet((item.keep ?: []) as Collection))
            break
        case "clearAliases":
            NAMES_WORK.get(k)?.clear()   // the last request wins, as it did when both shared one queue
            c.put("clearAliases", Boolean.TRUE)
            break
        default:
            c.put(item.kind as String, Boolean.TRUE)
    }
    return true
}

// The app's counters, loaded from the drain's last save the first time they are used after a restart.
private ConcurrentHashMap<String, Long> counts() {
    String k = app.id.toString()
    ConcurrentHashMap<String, Long> c = COUNTS.get(k)
    if (c != null) return c
    Map saved = (atomicState.drainState as Map) ?: [:]
    c = new ConcurrentHashMap<String, Long>()
    ((saved.counts ?: [:]) as Map).each { n, v -> c.put(n as String, v as Long) }
    ConcurrentHashMap<String, Long> had = COUNTS.putIfAbsent(k, c)
    if (had != null) return had
    COUNTS_SINCE.putIfAbsent(k, (saved.countsSince ?: now()) as Long)
    return c
}

private void count(String name, long n = 1L) {
    counts().merge(name, n, { Long a, Long b -> a + b } as java.util.function.BiFunction)
}

private long counted(String name) {
    return (counts().get(name) ?: 0L) as long
}

private void resetCounts() {
    counts().clear()
    COUNTS_SINCE.put(app.id.toString(), now())
    getChildDevices()?.each { dev ->
        try { dev.resetFrameCounts() } catch (Exception e) { logDebug "Bridge ${dev}: counts not reset (${e.message})" }
    }
    queueWork([kind: "tick"])   // the next pass saves the reset
    drain()
}

private ConcurrentLinkedQueue<Map> workQueue(String k) {
    return WORK.computeIfAbsent(k, { String x -> new ConcurrentLinkedQueue<Map>() } as java.util.function.Function)
}

// The next matched line, with the queue's count kept in step.
private Map pollMatch(ConcurrentLinkedQueue<Map> q) {
    Map item = q.poll()
    if (item != null) WORK_SIZE.get(app.id.toString())?.decrementAndGet()
    return item
}

private void countWorkDropped(String k, Map item) {
    count("e.workDropped")
    count("b:${item.bridgeDni}:workDropped".toString())
    ((item.filterIds ?: []) as List).each { count("f:${it}:workDropped".toString()) }
}

private boolean workPending(String k) {
    ConcurrentLinkedQueue<Map> q = WORK.get(k)
    return (q != null && !q.isEmpty()) || CONTROL.get(k)?.size() || NAMES_WORK.get(k)?.size()
}

// POST results for one URL since the drain last looked: counts, and the last result, which decides
// whether the URL backs off.
static Map mergePostResult(Map old, Map r) {
    Map m = old != null ? new LinkedHashMap(old) : [url: r.url, ok: 0, failed: 0, stop: false]
    if (r.ok) m.ok = (m.ok as int) + 1
    else {
        m.failed = (m.failed as int) + 1
        if ((r.status as int) in HTTP_STOP_STATUSES) m.stop = true
    }
    m.lastOk = r.ok as boolean
    m.shown = r.shown
    m.status = r.status
    m.reason = r.reason ?: m.reason
    m.retryAfter = r.ok ? m.retryAfter : r.retryAfter
    return m
}

// One thread at a time does the queued work, as a serial executor does: a caller that finds another
// thread draining leaves its item for it and returns. The drainer looks at the queue again after
// letting go, so an item added after its last poll is not stranded. A drainer that has worked
// DRAIN_BUDGET_MS lets go of its thread and leaves the rest to drainLater().
private void drain() {
    String k = app.id.toString()
    long started = now()
    while (workPending(k)) {
        if (DRAINING.putIfAbsent(k, Boolean.TRUE) != null) return
        try {
            drainPass(workQueue(k))
        } finally {
            DRAINING.remove(k)
        }
        if (now() - started >= DRAIN_BUDGET_MS) {
            if (workPending(k)) runInMillis(DRAIN_HANDOFF_MS, "drainLater")
            return
        }
    }
}

// The rest of a drain that ran out of time. A lost one heals within a minute: the tick drains too.
void drainLater() {
    drain()
}

// The drain thread's runtime data, loaded from state after a push or reboot.
private Map runtime() {
    String k = app.id.toString()
    Map rt = RUNTIME.get(k)
    if (rt != null) return rt
    if (!state.aliasSalt) atomicState.aliasSalt = UUID.randomUUID().toString()
    // Match counts live in memory only, so they start again at a reboot or code update; since says when.
    Map saved = drainStateLoad(atomicState.drainState as Map,
                               [notifyHold: atomicState.notifyHold, incidents: atomicState.incidents, httpBackoff: state.httpBackoff])
    Map hold = (saved.notifyHold ?: [:]) as Map
    Map<String, String> aliases = new LinkedHashMap<String, String>((state.nameAliases ?: [:]) as Map)
    Map<String, Integer> seen = new HashMap<String, Integer>()
    ((state.nameSeen ?: [:]) as Map).each { n, d -> seen.put(n as String, d as Integer) }
    // Aliases saved by earlier versions have no day; they count as seen today, so the first cleanup keeps them.
    if (state.nameSeen == null) aliases.keySet().each { String n -> seen.put(n, epochDay(now())) }
    rt = [aliases: aliases, seen: seen, seed: [:], aliasSavedAt: 0L,
          backoff: new HashMap<String, Map>((saved.httpBackoff ?: [:]) as Map), salt: atomicState.aliasSalt as String,
          incidents: copyIncidents((saved.incidents ?: [:]) as Map), legacyKeys: saved.legacy, sent: ((hold.sent ?: []) as List).collect { it as Long },
          held: loadHeld((hold.held ?: [:]) as Map), digestAt: (hold.digestAt ?: 0L) as long,
          fileErrors: new ConcurrentHashMap<String, Map>()]
    RUNTIME.put(k, rt)
    return rt
}

// Held notifications as saved: filter id -> [counts: [text: n], dropped:], copied so the drain thread owns them.
private static Map loadHeld(Map saved) {
    Map m = [:]
    saved.each { id, Map h ->
        Map<String, Integer> counts = new LinkedHashMap<>()
        ((h.counts ?: [:]) as Map).each { t, n -> counts.put(t as String, n as Integer) }
        m[id as String] = [counts: counts, dropped: (h.dropped ?: 0) as int]
    }
    return m
}

static int epochDay(long ms) { return (int) (ms.intdiv(86400000L)) }

// Saved incidents, copied so the drain thread owns its maps.
private static Map<String, Map> copyIncidents(Map saved) {
    Map<String, Map> m = new LinkedHashMap<>()
    saved.each { k, v -> m.put(k as String, new LinkedHashMap((v ?: [:]) as Map)) }
    return m
}

private String filterLosses(Map filter) {
    String f = "f:${filter.id}:".toString()
    long limited = counted(f + "limitedForIncident") + counted(f + "limitedDropped")
    Map slow = SLOW_PATTERNS.get(filterKey(filter))
    if (slow != null && slow.patterns != patternsOf(filter)) slow = null
    return [filterLossNote(limited, limitedLineCounts(filter)), slowPatternNote(slow)].findAll { it }.join("\n")
}

private List<String> fileLossText() {
    Map rt = RUNTIME.get(app.id.toString())
    Map errors = rt?.fileErrors as Map
    Map shared = rt?.fileShared as Map
    return (errors ? fileLossLines(errors, now(), location.timeZone) : []) +
        (shared ? fileSharedLines(shared, now(), location.timeZone) : [])
}

// Each bridge's frame counts and since, for the save. A bridge that can't answer keeps its last saved counts.
private Map collectFrameCounts() {
    Map saved = ((atomicState.drainState as Map)?.bridgeCounts ?: [:]) as Map
    Map out = [:]
    ((state.bridges ?: []) as List<Map>).each { Map br ->
        String dni = br.dni as String
        try {
            Map c = getChildDevice(dni)?.frameCounts() as Map
            if (c != null) {
                Map counts = new HashMap(c)
                Long since = counts.remove("since") as Long
                counts.remove("queued")
                out[dni] = [counts: counts, since: since]
                return
            }
        } catch (Exception e) {
            logDebug "Bridge ${br.label}: frame counts not read (${e.message})"
        }
        if (saved[dni]) out[dni] = saved[dni]
    }
    return out
}

// Called by a bridge (not a command) after a restart: its counts as last saved, [counts:, since:], or null.
Map savedFrameCounts(String bridgeDni) {
    return (((atomicState.drainState as Map)?.bridgeCounts ?: [:]) as Map)[bridgeDni] as Map
}

void appButtonHandler(String btn) {
    if (btn == "resetCounts") resetCounts()
}

// The balances as the main page shows them: each total, what it splits into, and what is still on its way.
private String accountingText() {
    Map<String, Map> bridgeCounts = [:]
    Map<String, String> labels = [:]
    ((state.bridges ?: []) as List<Map>).each { Map br ->
        ChildDeviceWrapper dev = getChildDevice(br.dni as String)
        labels["b:${br.dni}".toString()] = br.label as String
        try {
            if (dev) bridgeCounts[br.dni as String] = dev.frameCounts() as Map
        } catch (Exception e) {
            logDebug "Bridge ${br.label}: no frame counts (${e.message})"
        }
    }
    List<Map> filters = (state.filters ?: []) as List<Map>
    filters.each { Map f -> labels["f:${f.id}".toString()] = f.label as String }
    String k = app.id.toString()
    long waiting = (WORK_SIZE.get(k)?.get() ?: 0) as long
    List<Map> rows = accountingBalances(new HashMap(counts()), bridgeCounts, filters.collect { it.id?.toString() }, waiting)
    List<String> out = rows.collect { Map b -> balanceLine(b, labels) }
    out << "<small>Counts since ${countsSince()}. A line still queued or being sent, or a POST not yet answered, shows as on its way; with no lines arriving and nothing queued that is 0, so any other number is a lost line.</small>".toString()
    return out.join("<br>")
}

static String balanceLine(Map b, Map<String, String> labels) {
    String who = labels[b.scope as String] ?: (b.scope == "e" ? "All bridges" : b.scope as String)
    if ((b.scope as String).startsWith("file:")) who = "File ${(b.scope as String).substring(5)}"
    String parts = (b.parts as Map).findAll { k, v -> v }.collect { k, v -> "${v} ${k}" }.join(", ")
    String pending = b.pending ? "; <b>${b.pending} on its way</b>" : ""
    String note = b.note ? " (${b.note})" : ""
    return "${who}, ${b.name}: ${b.total}${parts ? ' = ' + parts : ''}${pending}${note}".toString()
}

// The four balances of the test plan's claim 1, from the app's counts (name -> n), each bridge's frame
// counts (dni -> map) and the matched lines waiting. pending = total - the sum of its parts: lines
// still on their way. With nothing arriving and nothing queued it is 0; anything else is a lost line.
static List<Map> accountingBalances(Map counts, Map<String, Map> bridges, List<String> filterIds, long waiting) {
    Closure<Long> n = { String key -> ((counts[key] ?: 0L) as long) }
    List<Map> out = []
    Closure add = { String scope, String name, long total, Map parts ->
        long sum = (parts.values().sum() ?: 0L) as long
        out << [scope: scope, name: name, total: total, parts: parts, pending: total - sum]
    }
    bridges.each { String dni, Map c ->
        Closure<Long> b = { String key -> ((c[key] ?: 0L) as long) }
        add("b:${dni}".toString(), "frames", b("received"), ["not watched": b("notWatched"), "dropped, queue full": b("queueDropped"),
            "cleared at reconnect": b("queueCleared"), "without a type": b("noType"), "its own device": b("ownDevice"),
            "passed": b("passed"), "failed": b("parseFailed"), "queued": b("queued")])
        out.last().note = b("cut") ? "${b('cut')} cut to their first 4096 characters".toString() : null
    }
    add("e", "lines", n("e.admitted"), ["Log Monitor's own": n("e.ownLine"), "no filters": n("e.noFilters"),
        "no filter took": n("e.unmatched"), "matched": n("e.matched"), "dropped, outputs behind": n("e.workDropped")])
    filterIds.each { String id ->
        String f = "f:${id}:"
        String scope = "f:${id}"
        add(scope, "lines seen", n(f + "seen"), ["other bridge": n(f + "otherBridge"), "bad pattern": n(f + "patternError"),
            "pattern too slow": n(f + "patternTimeout"), "check failed": n(f + "failed"), "no match": n(f + "noMatch"),
            "taken": n(f + "taken"), "held back, counted in incidents": n(f + "limitedForIncident"),
            "held back": n(f + "limitedDropped")])
        add(scope, "to its outputs", n(f + "taken") + n(f + "limitedForIncident"), ["dropped, outputs behind": n(f + "workDropped"),
            "done": n(f + "executed"), "filter deleted first": n(f + "filterGone"), "outputs failed": n(f + "itemFailed")])
        add(scope, "notification", n(f + "executed"), ["off": n(f + "notifyOff"), "loop guard": n(f + "loopGuarded"),
            "repeat of an open incident": n(f + "merged"), "held for a summary": n(f + "held"), "sent": n(f + "sent")])
        if (n(f + "postIssued") || n(f + "postPaused") || n(f + "postThrew")) {
            add(scope, "POSTs", n(f + "postIssued"), ["ok": n(f + "postOk"), "failed": n(f + "postFailed")])
        }
    }
    counts.keySet().findAll { (it as String).startsWith("file:") && (it as String).endsWith(":rows") }.sort().each { String key ->
        String file = key.substring(0, key.length() - 5)
        add(file, "rows", n(key), ["written": n(file + ":written"), "file unreadable": n(file + ":lostReadFailed"),
            "write failed": n(file + ":lostWriteFailed"), "cut by the size limit": n(file + ":cutBySize")])
    }
    out.find { it.scope == "e" }?.waiting = waiting
    return out
}

private String countsSince() {
    counts()
    Long since = COUNTS_SINCE.get(app.id.toString())
    return since != null ? new Date(since).format("MMM d HH:mm", location.timeZone) : null
}

// A bridge from before gapStats() has none to show.
private String bridgeGapNote(ChildDeviceWrapper dev) {
    if (dev == null) return ""
    try {
        return gapNote(dev.gapStats() as Map, now(), location.timeZone)
    } catch (Exception e) {
        return ""
    }
}

// A bridge from before loginRejectedSince() has none to show.
private String bridgeLoginNote(ChildDeviceWrapper dev) {
    if (dev == null) return ""
    try {
        return loginNote(dev.loginRejectedSince() as Long, now(), location.timeZone)
    } catch (Exception e) {
        return ""
    }
}

private String matchedText(Map filter) {
    if (filter == null) return ""
    String f = "f:${filter.id}:".toString()
    long n = counted(f + "taken") + counted(f + "limitedForIncident") + counted(f + "limitedDropped")
    return "Events matched: ${n} since ${countsSince()}".toString()
}

private void drainPass(ConcurrentLinkedQueue<Map> q) {
    Map rt = runtime()
    Map<String, StringBuilder> rows = [:]   // file name -> rows, written once per pass
    Set<String> dirty = [] as Set
    List<Map> filters = (state.filters ?: []) as List<Map>
    runControl(rt, filters, dirty)
    Map item
    int n = 0
    while (n < MAX_WORK_PER_PASS && (item = pollMatch(q)) != null) {
        n++
        try {
            switch (item.kind) {
                case "match":
                    Map views = [:]   // masked forms of this entry, built once for all the filters that match
                    Set<String> limited = ((item.limitedIds ?: []) as List).collect { it?.toString() } as Set
                    (item.filterIds as List).each { id ->
                        Map filter = filters.find { it.id?.toString() == id?.toString() }
                        if (!filter) {
                            count("f:${id}:filterGone".toString())
                            return
                        }
                        try {
                            executeOutputs(item, filter, views, rt, rows, id?.toString() in limited)
                            count("f:${id}:executed".toString())
                        } catch (Exception e) {
                            count("f:${id}:itemFailed".toString())
                            if (warnDue(LOSS_WARNED, "${app.id}:item:${id}".toString(), now(), PATTERN_WARN_INTERVAL_MS)) {
                                logWarn "${filter.label}: a matched line's outputs failed (${maskSecrets(e.message)})"
                            }
                        }
                    }
                    if (views.learned) rt.aliasDirty = true
                    break
            }
        } catch (Exception e) {
            logWarn "Queued ${item.kind} failed: ${maskSecrets(e.message)}"
        }
    }
    long dropped = counted("e.workDropped")
    long warned = (rt.dropWarnedAt ?: 0L) as long
    if (dropped < warned) rt.dropWarnedAt = warned = 0L   // counts were reset
    if (dropped > warned && warnDue(LOSS_WARNED, "${app.id}:work".toString(), now(), 3600000L)) {
        logWarn "${dropped - warned} matched lines were dropped: ${MAX_MATCH_ITEMS} were already waiting for the outputs"
        rt.dropWarnedAt = dropped
    }
    rows.each { String file, StringBuilder sb -> appendToFile(rt, file, sb.toString()) }
    // atomicState, written while this thread holds the drain: a state write would be saved when this
    // execution ends, and two executions can end in the other order, leaving the older snapshot.
    // Names learned from log lines are saved at most once a minute: each save writes the app's whole
    // state. One lost to a reboot comes back with the same alias, made from the salt, unless two names
    // compete for one alias.
    if (rt.namesFull && warnDue(LOSS_WARNED, "${app.id}:names".toString(), now(), 86400000L)) {
        logWarn "The name alias list is full (${MAX_NAMES} names); new names get a placeholder made from a hash until the daily cleanup frees room"
    }
    rt.namesFull = false
    if ("aliases" in dirty || (rt.aliasDirty && now() - (rt.aliasSavedAt as long) >= 60000L)) {
        if (rt.aliases) {
            atomicState.nameAliases = new LinkedHashMap(rt.aliases as Map)
            atomicState.nameSeen = new HashMap(rt.seen as Map)
        } else {
            atomicState.remove("nameAliases")
            atomicState.nameSeen = [:]
        }
        rt.aliasDirty = false
        rt.aliasSavedAt = now()
    }
    // The budget, held notifications, incidents and POST backoff are one key, written when any of them
    // changed (the budget at most once a minute, on the tick): a reboot or code update keeps them.
    if (rt.incChanged) dirty << "incidents"
    // Counts ride along: with every change, and at least once a minute (the tick) while they move. The
    // bridges' counts are saved here too: a driver can't save its own safely (see the bridge's FRAME_COUNTS).
    Map bridgeCounts = "tick" in dirty ? collectFrameCounts() : (rt.bridgeCounts ?: [:]) as Map
    if ("tick" in dirty && [counts(), bridgeCounts].hashCode() != rt.countsSavedHash) dirty << "counts"
    if (dirty.any { it in ["backoff", "notify", "incidents", "counts"] }) {
        rt.countsSavedHash = [counts(), bridgeCounts].hashCode()
        rt.bridgeCounts = bridgeCounts
        atomicState.drainState = drainStateSnapshot(rt) + [counts: new HashMap(counts()), countsSince: COUNTS_SINCE.get(app.id.toString()),
                                                           bridgeCounts: bridgeCounts]
        rt.notifyChanged = false
        rt.incChanged = false
        rt.incTouched = false
        if (rt.legacyKeys) {
            ["notifyHold", "incidents", "httpBackoff"].each { atomicState.remove(it) }
            rt.legacyKeys = false
        }
    }
}

// Control work, all of it, before the pass's matched lines: peers, POST results, then prune (so a result
// for a URL just removed doesn't bring its backoff back), clearAliases, the alias reads, then the tick.
private void runControl(Map rt, List<Map> filters, Set<String> dirty) {
    String k = app.id.toString()
    ConcurrentHashMap<String, Object> c = CONTROL.get(k)
    List<String> keys = c != null ? (c.keySet() as List<String>) : []
    keys.findAll { it.startsWith("peers|") }.each { String key ->
        Map v = c.remove(key) as Map
        if (v == null) return
        control("peers") {
            Map all = applyPeers((atomicState.bridgePeers ?: [:]) as Map, key.substring(6), v.peers as Map)
            if (all != null) {
                atomicState.bridgePeers = all
                PEERS.remove(k)
            }
        }
    }
    keys.findAll { it.startsWith("bridgeNotice|") }.each { String key ->
        Map n = c.remove(key) as Map
        if (n == null) return
        control("bridgeNotice") { sendBridgeNotice(key.substring(13), n) }
    }
    keys.findAll { it.startsWith("post|") }.each { String key ->
        Map r = c.remove(key) as Map
        if (r == null) return
        control("post") {
            recordPostResult(rt, r)
            dirty << "backoff"
        }
    }
    Set keep = c?.remove("prune") as Set
    if (keep != null) control("prune") {
        if ((rt.backoff as Map).keySet().removeIf { !(it in keep) }) dirty << "backoff"
    }
    if (c?.remove("clearAliases") != null) control("clearAliases") {
        (rt.aliases as Map).clear()
        (rt.seen as Map).clear()
        NAME_ORDER.keySet().removeIf { it.startsWith("${app.id}:") }
        dirty << "aliases"
    }
    ConcurrentLinkedQueue<Map> nq = NAMES_WORK.get(k)
    Map item
    while (nq != null && (item = nq.poll()) != null) {
        Map part = item
        control("names") {
            if (registerNames(rt, part.names as List, (part.skip ?: []) as List)) dirty << "aliases"
            if (part.seed != null && seedPart(rt.seed as Map, part.seed.toString(), part.part as String, part.names as List)) {
                int dropped = pruneNames(rt.aliases as Map, rt.seen as Map, (rt.seed as Map).names as Set, epochDay(now()))
                (rt.seed as Map).clear()
                if (dropped) {
                    NAME_ORDER.keySet().removeIf { it.startsWith("${app.id}:") }
                    dirty << "aliases"
                    logDebug "Name aliases: ${dropped} names no longer on the hub or in the logs dropped"
                }
            }
        }
    }
    if (c?.remove("tick") != null) control("tick") {
        dirty << "tick"
        incidentTick(rt, filters)
        if (rt.incTouched) dirty << "incidents"
        if (rt.notifyChanged) dirty << "notify"
    }
}

private void control(String kind, Closure work) {
    try {
        work()
    } catch (Exception e) {
        logWarn "Queued ${kind} failed: ${maskSecrets(e.message)}"
    }
}

// What the drain saves: copies, so a later change in memory can't reach the saved value.
static Map drainStateSnapshot(Map rt) {
    Map held = [:]
    (rt.held as Map).each { id, Map h -> held[id] = [counts: new LinkedHashMap(h.counts as Map), dropped: h.dropped] }
    return [notifyHold: [sent: new ArrayList(rt.sent as List), held: held, digestAt: rt.digestAt],
            incidents: new LinkedHashMap(rt.incidents as Map), httpBackoff: new HashMap(rt.backoff as Map)]
}

// The saved drain state, or what earlier versions saved under three keys; legacy says to remove those.
static Map drainStateLoad(Map saved, Map old) {
    if (saved != null) return saved + [legacy: false]
    boolean any = old.values().any { it != null }
    return [notifyHold: old.notifyHold, incidents: old.incidents, httpBackoff: old.httpBackoff, legacy: any]
}

// The peer map with one bridge's entry set (peers) or removed (null); null when nothing changes.
static Map applyPeers(Map all, String dni, Map peers) {
    if (peers == null ? !all.containsKey(dni) : all[dni] == peers) return null
    Map out = new LinkedHashMap(all)
    if (peers == null) out.remove(dni) else out[dni] = peers
    return out
}

// ============================================================================
// Filter Matching
// ============================================================================

// Null when the pattern is blank or compiles, else the reason.
static String patternError(String pattern) {
    if (!pattern) return null
    try {
        java.util.regex.Pattern.compile(pattern)
        return null
    } catch (java.util.regex.PatternSyntaxException e) {
        return e.description
    }
}

// True when a bridge address names the hub this code runs on: blank, loopback, localhost or the
// hub's own IP, with any port. The bridge driver has the same function.
static boolean isOwnHubAddress(String address, String hubIp) {
    String a = (address ?: "").trim().toLowerCase().replaceFirst(/^[a-z]+:\/\//, "")
    int slash = a.indexOf('/')
    if (slash >= 0) a = a.substring(0, slash)
    String host = a.replaceFirst(/:\d+$/, "")
    return !host || host == "127.0.0.1" || host == "localhost" || (hubIp && host == hubIp.trim().toLowerCase())
}

// True when the bridge reads the hub this app runs on. Log ids are per hub, so the loop guards on
// app and device ids apply only to such a bridge. An unknown bridge is not local.
static boolean isLocalBridge(List<Map> bridges, String dni, String hubIp) {
    Map br = bridges?.find { Map b -> b.dni == dni }
    return br != null && isOwnHubAddress(br.hubAddress as String, hubIp)
}

// True when a line goes to no output: this app's own line on the local hub, or a line from a Log Monitor
// on a remote hub. Each line a filter takes is logged by the app, so two hubs whose filters watch app
// lines would pass the same line back and forth through their logs, whatever the outputs.
static boolean ownAppLine(Map entry, boolean local, String appId, Map peer) {
    if (entry.type != "app") return false
    String id = entry.id?.toString()
    if (local) return id == appId
    return peer != null && (peer.apps as Collection)?.contains(id)
}

// True when a line must not notify: it comes from one of this app's notification devices on the local
// hub, or, on a remote hub, from a Log Monitor there or a device it notifies through. Each failed
// notification logs an error, so without this two hubs that read each other's logs would answer each
// other's failures with notifications that fail in turn. peer: [apps:, notifiers:] or null.
static boolean notifyLoopLine(Map entry, boolean local, Collection ownNotifiers, Map peer) {
    String id = entry.id?.toString()
    if (local) return entry.type == "dev" && ownNotifiers?.contains(id)
    if (peer == null) return false
    if (entry.type == "dev") return (peer.notifiers as Collection)?.contains(id)
    if (entry.type == "app") return (peer.apps as Collection)?.contains(id)
    return false
}

// True when key has not been warned about within intervalMs; records the warn.
static boolean warnDue(ConcurrentHashMap<String, Long> warned, String key, long nowMs, long intervalMs) {
    Long last = warned.get(key)
    if (last != null && nowMs - last < intervalMs) return false
    warned.put(key, nowMs)
    return true
}

// A comma-separated id list as a set, parsed once per distinct text rather than once per line.
// Spaces are trimmed and empty items dropped.
static Set<String> idSet(String text) {
    if (!text) return [] as Set<String>
    Set<String> hit = ID_SETS.get(text)
    if (hit != null) return hit
    Set<String> ids = text.split(',').collect { it.trim() }.findAll { it } as Set<String>
    if (ID_SETS.size() < MAX_ID_SETS) ID_SETS.put(text, ids)
    return ids
}

// The filter's per-minute limit: 0 is no limit; a filter saved without one gets 30.
static int perMinuteLimit(Map filter) {
    return filter.maxPerMinute != null ? filter.maxPerMinute as int : 30
}

// A pattern compiled once per distinct text; old texts stay until a code update, so the size is capped.
static Pattern compiledPattern(String text) {
    Pattern hit = PATTERNS.get(text)
    if (hit != null) return hit
    Pattern p = Pattern.compile(text)
    if (PATTERNS.size() < MAX_PATTERNS) PATTERNS.put(text, p)
    return p
}

// A filter's patterns together, which key a filter's slow-match record.
static String patternsOf(Map filter) {
    return "${filter.includePattern ?: ''}\u0000${filter.excludePattern ?: ''}\u0000${filter.excludeNames ?: ''}".toString()
}

// Lines that a pattern which backtracks heavily takes long on: log-like text, and the pattern's own
// literal characters repeated, each 250 characters. Used when a pattern is saved.
static List<String> patternTestLines(String pattern) {
    String filler = "Kitchen Motion: temperature 21.5, battery 87%, status=online (lqi 200; rssi -60) [cluster 0x0402] "
    String lits = (pattern ?: "").replaceAll(/\\./, "").replaceAll(/[\[\](){}*+?|^$.]/, "")
    if (!lits.trim()) lits = "a"
    return [filler, lits + " "].collect { String unit -> (unit * (250.intdiv(unit.length()) + 1)).substring(0, 250) }
}

// chars, when given, wraps the name or message before each pattern searches it (a time limit); null searches it as is.
private static boolean matchesFilter(Map logEntry, Map filter, Closure<CharSequence> chars = null) {
    String type = logEntry.type as String
    if (type == "dev" && !(filter.monitorDev as boolean)) return false
    if (type == "app" && !(filter.monitorApp as boolean)) return false
    if (type == "sys" && !(filter.monitorSys as boolean)) return false

    List<String> levels = filter.levels as List<String>
    if (!levels?.contains(logEntry.level as String)) return false

    // An exclusion beats an inclusion. System lines have no id lists.
    String id = logEntry.id?.toString()
    if (type == "dev" && id in idSet(filter.excludeDeviceIds as String)) return false
    if (type == "app" && id in idSet(filter.excludeAppIds as String)) return false

    Set<String> deviceIds = idSet(filter.deviceIds as String)
    Set<String> appIds = idSet(filter.appIds as String)
    if (deviceIds || appIds) {
        boolean idMatch = (type == "dev" && id in deviceIds) || (type == "app" && id in appIds)
        if (!idMatch) return false
    }

    String excludeNames = filter.excludeNames as String
    if (excludeNames && type != "sys") {
        String name = logEntry.name as String ?: ""
        if (compiledPattern(excludeNames).matcher(chars ? chars(name) : name).find()) return false
    }

    String includePattern = filter.includePattern as String
    String excludePattern = filter.excludePattern as String
    if (!includePattern && !excludePattern) return true
    String msg = logEntry.msg as String ?: ""
    if (includePattern && !compiledPattern(includePattern).matcher(chars ? chars(msg) : msg).find()) return false
    if (excludePattern && compiledPattern(excludePattern).matcher(chars ? chars(msg) : msg).find()) return false
    return true
}

// The bridge is part of the identity: the same line from two hubs is two lines.
private boolean isDuplicate(Map logEntry, Map filter, String bridgeDni) {
    // 0 turns dedupe off, so only a missing value takes the default
    int window = filter.dedupeWindow != null ? filter.dedupeWindow as int : 5
    if (window == 0) return false

    long ts = now()
    long windowMs = window * 1000L
    String signature = "${bridgeDni}:${logEntry.type}:${logEntry.level}:${logEntry.name}:${logEntry.msg}"

    ConcurrentHashMap<String, Long> seen = RECENT_EVENTS.computeIfAbsent(filterKey(filter),
        { String k -> new ConcurrentHashMap<String, Long>() } as java.util.function.Function)

    // Atomic check-and-insert, so the map stays correct without relying on singleThreaded.
    Long prev = seen.putIfAbsent(signature, ts)
    if (prev != null) {
        if ((ts - prev) < windowMs) return true
        if (!seen.replace(signature, prev, ts)) return true
    }

    // Drop expired entries, then the oldest beyond the cap. remove(key, value) leaves an
    // entry alone if it was refreshed meanwhile.
    seen.each { String sig, Long seenAt ->
        if ((ts - seenAt) >= windowMs) seen.remove(sig, seenAt)
    }
    int excess = seen.size() - MAX_DEDUPE_HISTORY
    if (excess > 0) {
        (seen.entrySet() as List).sort { it.value }.take(excess).each { seen.remove(it.key, it.value) }
    }
    return false
}

private boolean isRateLimited(Map filter) {
    int limit = perMinuteLimit(filter)
    if (limit == 0) return false
    int thisMinute = EVENTS_THIS_MINUTE.computeIfAbsent(filterKey(filter),
        { String k -> new AtomicInteger() } as java.util.function.Function).incrementAndGet()

    if (thisMinute > limit) {
        logDebug "Rate limit exceeded for ${filter.label} (${limit}/min)"
        return true
    }
    return false
}

// ============================================================================
// Notification incidents
// ============================================================================
// A line that repeats is one incident, as in Alertmanager or Sentry: the first occurrence notifies,
// repeats are counted, a repeat that arrives after the reminder delay sends a reminder with the count
// (the delay doubles each time, up to 24 h), and once the repeats stop a last notice gives the count.
// Only the notification output works this way; file and POST outputs get every line. Incidents live
// on the drain thread (RUNTIME) and are saved to atomicState on open, reminder and close, and once a
// minute while repeats are being counted. A notification budget across all filters holds the rest
// and sends them as one summary per filter every 15 minutes.
// Everything from here to "End of incidents" is static, so tests/test-incidents.groovy runs it off the hub.

@Field static final int DEFAULT_NOTIFY_BUDGET = 20
@Field static final long MAX_REMIND_MS = 86400000L
// A line seen once stays known this long, so an hourly or daily repeat joins its incident.
@Field static final long SINGLE_KEEP_MS = 86400000L
@Field static final int MAX_INCIDENTS = 50
@Field static final int INCIDENT_TEXT_MAX = 900  // the last notice carries it; with its prefix it stays under SUMMARY_MAX
@Field static final int SUMMARY_MAX = 1000      // Pushover's message limit is 1024
@Field static final long DIGEST_INTERVAL_MS = 900000L

// Groovy's MissingMethodException lists the argument values, which change with the data.
@Field static final Pattern FP_ARG_VALUES = ~/(argument types: \(.*?\)) values: .*$/
@Field static final Pattern FP_UUID = ~/(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b/
@Field static final Pattern FP_HEX = ~/(?i)\b0x[0-9a-f]+\b/
// Numbers vary between repeats of one fault, except the source line of an exception.
@Field static final Pattern FP_NUM = ~/(?<![\d.])(?<!line )\d+(?:\.\d+)?/

static int remindMinutes(Map filter) { return filter.remindAfter != null ? filter.remindAfter as int : 60 }
static int quietMinutes(Map filter) { return filter.closeAfter != null ? filter.closeAfter as int : 30 }

// True when a line held back by dedupe or the per-minute limit still counts: the filter notifies
// with incidents, so the line adds to its incident's count or opens a new one.
static boolean limitedLineCounts(Map filter) {
    return (filter.outputNotify as boolean) && filter.notifySettingsKey && remindMinutes(filter) > 0
}

// What makes two lines the same incident: where they come from (bridge, type, id, level, not the
// name, which can change) and the message with its varying parts replaced. The message goes into
// the key as a hash, since every incident's key is saved with the app's state.
static String fingerprint(String bridgeDni, Map e) {
    String msg = e.msg as String ?: ""
    msg = FP_ARG_VALUES.matcher(msg).replaceFirst('$1')
    msg = FP_UUID.matcher(msg).replaceAll("#")
    msg = FP_HEX.matcher(msg).replaceAll("#")
    msg = FP_NUM.matcher(msg).replaceAll("#")
    msg = msg.replaceAll(/\s+/, " ").trim()
    byte[] digest = java.security.MessageDigest.getInstance("MD5").digest(msg.getBytes("UTF-8"))
    String hash = (0..<8).collect { int i -> String.format("%02x", digest[i] & 0xff) }.join()
    return "${bridgeDni}|${e.type}|${e.id != null ? e.id : e.name}|${e.level}|${hash}".toString()
}

// The first notice of a line, cut as the reminders and summaries are, to fit Pushover.
static String noticeText(String label, String formatted) {
    return clip("${label}: ${formatted}".toString(), SUMMARY_MAX)
}

static String clip(String s, int max) {
    if (s == null || s.length() <= max) return s
    return s.substring(0, max - 1) + "…"
}

// One notifiable occurrence. Returns [action: "notify" | "remind" | "suppress", count, firstAt].
// remindMs <= 0 turns incidents off for the filter: every occurrence notifies. The text, a String
// or a Closure giving one, is kept at the first repeat: only an incident that repeated shows it
// (last notice, main page). A new incident past MAX_INCIDENTS pushes out the least recent one.
static Map incidentStep(Map<String, Map> incidents, String key, Object filterId, long nowMs, long remindMs, Object text) {
    Map inc = incidents[key]
    if (remindMs <= 0) {
        if (inc != null) incidents.remove(key)
        return [action: "notify", count: 1, firstAt: nowMs]
    }
    if (inc == null) {
        if (incidents.size() >= MAX_INCIDENTS) {
            String oldest = incidents.min { (it.value as Map).lastAt as long }.key
            incidents.remove(oldest)
        }
        incidents[key] = [filterId: filterId?.toString(), firstAt: nowMs, lastAt: nowMs, count: 1, step: 0,
                          remindAt: nowMs + remindMs]
        return [action: "notify", count: 1, firstAt: nowMs]
    }
    int count = (inc.count as int) + 1
    inc.count = count
    inc.lastAt = nowMs
    if (inc.text == null) inc.text = clip(text instanceof Closure ? (text as Closure).call() as String : text as String, INCIDENT_TEXT_MAX)
    if (nowMs < (inc.remindAt as long)) return [action: "suppress", count: count, firstAt: inc.firstAt as long]
    int step = (inc.step as int) + 1
    inc.step = step
    inc.remindAt = nowMs + Math.min(remindMs << Math.min(step, 10), MAX_REMIND_MS)
    return [action: "remind", count: count, firstAt: inc.firstAt as long]
}

// How long an incident waits for a repeat before it ends: a day for a line seen once, else the
// quiet period or three mean intervals between repeats, whichever is longer.
static long idleLimit(Map inc, long quietMs) {
    int count = inc.count as int
    if (count <= 1) return SINGLE_KEEP_MS
    long mean = ((inc.lastAt as long) - (inc.firstAt as long)).intdiv(count - 1)
    return Math.max(quietMs, 3L * mean)
}

// Ends idle incidents. quietMsFor(filterId) gives the filter's quiet period, or null when the filter
// is gone or no longer uses incidents, which drops its incidents silently. Beyond MAX_INCIDENTS the
// least recent go silently too. Returns [ended: incidents that repeated, so get a last notice; changed].
static Map endIdle(Map<String, Map> incidents, long nowMs, Closure<Long> quietMsFor) {
    List<Map> ended = []
    boolean changed = false
    for (String key : (incidents.keySet() as List<String>)) {
        Map inc = incidents[key]
        Long quietMs = quietMsFor(inc.filterId)
        if (quietMs == null) { incidents.remove(key); changed = true; continue }
        if (nowMs - (inc.lastAt as long) >= idleLimit(inc, quietMs)) {
            incidents.remove(key)
            changed = true
            if ((inc.count as int) > 1) ended << inc
        }
    }
    int excess = incidents.size() - MAX_INCIDENTS
    if (excess > 0) {
        (incidents.entrySet() as List).sort { (it.value as Map).lastAt as long }.take(excess).each { incidents.remove(it.key) }
        changed = true
    }
    return [ended: ended, changed: changed]
}

static String clock(long ms, long nowMs, TimeZone tz) {
    return new Date(ms).format(nowMs - ms < 86400000L ? "HH:mm" : "MMM d HH:mm", tz)
}

static String reminderText(String label, Map step, String formatted, long nowMs, TimeZone tz) {
    return clip("${label}: still happening, ${step.count}× since ${clock(step.firstAt as long, nowMs, tz)}: ${formatted}".toString(), SUMMARY_MAX)
}

static String endedText(String label, Map inc, long nowMs, TimeZone tz) {
    return clip("${label}: stopped after ${inc.count}× from ${clock(inc.firstAt as long, nowMs, tz)} to ${clock(inc.lastAt as long, nowMs, tz)}: ${inc.text}".toString(), SUMMARY_MAX)
}

// True when the hour's budget is used up. Drops send times older than an hour.
static boolean budgetFull(List<Long> sent, long nowMs, int perHour) {
    sent.removeAll { Long t -> nowMs - t >= 3600000L }
    return perHour > 0 && sent.size() >= perHour
}

// Holds one notification for the filter's next summary: h is [counts: [text: n], dropped:]. Identical
// texts (the filter's label left off) are counted; a new text is kept only while the texts kept fit in a
// summary, which keeps what is saved small. Past that it is only counted, in dropped.
static void holdText(Map h, String label, String text) {
    String prefix = "${label}: "
    String k = text.startsWith(prefix) ? text.substring(prefix.length()) : text
    Map<String, Integer> counts = h.counts as Map<String, Integer>
    if (counts.containsKey(k)) {
        counts[k] = (counts[k] as int) + 1
    } else if (((counts.keySet().sum { String s -> s.length() } ?: 0) as int) + k.length() <= SUMMARY_MAX) {
        counts[k] = 1
    } else {
        h.dropped = ((h.dropped ?: 0) as int) + 1
    }
}

// One summary of held notifications, identical ones counted, cut to SUMMARY_MAX.
static String digestText(String label, Map<String, Integer> counts, int dropped, int perHour) {
    int total = ((counts.values().sum() ?: 0) as int) + dropped
    String body = counts.collect { String k, Integer n -> n > 1 ? "${n}× ${k}" : k }.join(" | ")
    String head = "${label}: ${total} notification${total == 1 ? '' : 's'} held back (over ${perHour} an hour): "
    return clip(head + body, SUMMARY_MAX)
}

// Log text and exception messages come from devices, apps and other hubs, and the bridge undoes the socket's
// own escaping: on a page they are shown as text, never as markup. Escaped after clipping, so no entity is cut.
static String htmlText(String s) {
    if (s == null) return ""
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;").replace("'", "&#39;")
}

// Main-page lines for incidents that have repeated.
static List<String> incidentLines(Map incidents, List<Map> filters, long nowMs, TimeZone tz) {
    Map<String, String> labels = filters.collectEntries { Map f -> [(f.id?.toString()): f.label as String] }
    return incidents.values().findAll { Map inc -> (inc.count as int) > 1 }
        .sort { Map inc -> -(inc.lastAt as long) }
        .collect { Map inc ->
            "${labels[inc.filterId as String] ?: '?'}: ${inc.count}× since ${clock(inc.firstAt as long, nowMs, tz)}, last ${clock(inc.lastAt as long, nowMs, tz)}: ${htmlText(clip(inc.text as String, 120))}".toString()
        }
}

// End of incidents

// ============================================================================
// Losses and the log file
// ============================================================================
// What the app could not deliver is counted in memory and shown on the main page: lines held back
// by dedupe or the per-minute limit, failed file writes and each bridge's gaps.
// Everything from here to "End of losses" is static, so tests/test-losses.groovy runs it off the hub.

@Field static final int DEFAULT_LOG_FILE_KB = 512
@Field static final int FILE_TAIL_CHARS = 64

// One CSV field: quoted, quotes doubled, line breaks as spaces, so every row is one line and
// cutting the file at a line start never splits a row.
static String csvField(String s) {
    return '"' + (s ?: "").replace('"', '""').replaceAll(/[\r\n]+/, " ") + '"'
}

// The file after the rows are added, cut to its newest maxChars at a line start.
// Drops the oldest rows of sb until it fits in maxChars, cut at a line start as keepTail cuts; returns
// how many rows went.
static long trimRows(StringBuilder sb, int maxChars) {
    if (sb.length() <= maxChars) return 0L
    int nl = sb.indexOf("\n", sb.length() - maxChars - 1)
    int end = nl < 0 ? sb.length() : nl + 1
    long rows = rowCount(sb.substring(0, end))
    sb.delete(0, end)
    return rows
}

static String keepTail(String existing, String add, int maxChars) {
    String s = existing + add
    if (s.length() <= maxChars) return s
    int nl = s.indexOf('\n', s.length() - maxChars - 1)
    return nl < 0 ? "" : s.substring(nl + 1)
}

// The filter's note on the main page. A failed notification is not among them: the app never sees one
// (see sendNotice).
static String filterLossNote(long limited, boolean counted) {
    return limited > 0 ? "<b>${limited} held back by dedupe or the rate limit${counted ? ' (counted in incidents)' : ''}</b>".toString() : ""
}

// A filter whose patterns were slow on a line: [ms:, timeouts:]. Null gives nothing.
static String slowPatternNote(Map slow) {
    if (slow == null) return ""
    long skipped = (slow.timeouts ?: 0L) as long
    String s = "patterns took ${slow.ms} ms on one line, so each line now gets at most ${MATCH_LIMIT_MS} ms".toString()
    if (skipped > 0) s += "; ${skipped} line${skipped == 1 ? '' : 's'} took longer and ${skipped == 1 ? 'was' : 'were'} skipped".toString()
    return "<b>${s}</b> (saving the filter lifts the limit)".toString()
}

// A log file something else also writes: [file: [count:, at:, kind:]], kind "appended" or "replaced".
static List<String> fileSharedLines(Map shared, long nowMs, TimeZone tz) {
    return shared.collect { k, Map e ->
        String what = e.kind == "replaced" ? "rows this app wrote were gone" : "rows were added after this app's"
        "<b>${k}: written by something else too</b> (${e.count}×, last ${clock(e.at as long, nowMs, tz)}: ${what}). File Manager has no append, so when two writers share a file the last upload wins and rows are lost; give this filter a file of its own".toString()
    }
}

// Whether something else wrote the file since this app last did, from the end of what it wrote:
// null (it did not, or nothing to compare), "appended" (rows follow ours) or "replaced" (ours are gone).
static String otherWriter(String existing, String lastTail) {
    if (!lastTail || existing.endsWith(lastTail)) return null
    return existing.contains(lastTail) ? "appended" : "replaced"
}

// One line per log file that lost rows: [file: [count:, at:, reason:]].
static List<String> fileLossLines(Map fileErrors, long nowMs, TimeZone tz) {
    return fileErrors.collect { k, Map e ->
        long n = e.count as long
        "<b>${k}: ${n} write${n == 1 ? '' : 's'} lost</b>, last ${clock(e.at as long, nowMs, tz)}: ${htmlText(e.reason as String)}".toString()
    }
}

// A bridge's gaps in the log stream, from its gapStats(): [gaps:, downMs:, downSince:].
static String gapNote(Map g, long nowMs, TimeZone tz) {
    if (!g) return ""
    List<String> parts = []
    if (g.downSince != null) parts << "no logs since ${clock(g.downSince as long, nowMs, tz)}".toString()
    int gaps = (g.gaps ?: 0) as int
    if (gaps > 0) {
        long mins = Math.round(((g.downMs ?: 0L) as long) / 60000.0d)
        parts << "${gaps} gap${gaps == 1 ? '' : 's'} (${mins} min without logs)".toString()
    }
    return parts ? "<b>${parts.join(', ')}</b>".toString() : ""
}

// A bridge whose hub turns its login down, from its loginRejectedSince().
static String loginNote(Long since, long nowMs, TimeZone tz) {
    return since == null ? "" : "<b>login rejected since ${clock(since, nowMs, tz)}</b>".toString()
}

// The notification for a bridge's rejected login: n is [kind: first|remind|recovered, host:, since:].
static String bridgeLoginText(String label, Map n, long nowMs, TimeZone tz) {
    String since = clock(n.since as long, nowMs, tz)
    switch (n.kind) {
        case "first":
            return "Log Monitor: bridge ${label} can't log in to ${n.host}; that hub rejected the username or password, " +
                "so its logs are not watched. Fix the password on the bridge device or the account on that hub; the bridge retries every hour."
        case "remind":
            return "Log Monitor: bridge ${label} still can't log in to ${n.host} (since ${since}); its logs are not watched."
        case "recovered":
            return "Log Monitor: bridge ${label} logs in to ${n.host} again; its logs were not watched from ${since} to ${clock(nowMs, nowMs, tz)}."
    }
    return null
}

// End of losses

// ============================================================================
// Output Actions
// ============================================================================

// The entry as outputs see it: secrets masked always, and with hidePrivate also names aliased
// and identifiers masked. Matching and dedupe use the raw entry.
private Map entryView(Map logEntry, String bridgeDni, boolean hidePrivate, Map views, Map rt) {
    String key = hidePrivate ? "private" : "secrets"
    if (views[key]) return views[key] as Map
    String bridge = bridgeLabelForDni(bridgeDni)
    String name = logEntry.name as String ?: ""
    String msg = maskSecrets(logEntry.msg as String ?: "")
    if (hidePrivate) {
        Map<String, String> aliases = rt.aliases as Map<String, String>
        Map<String, Integer> seen = rt.seen as Map<String, Integer>
        int today = epochDay(now())
        boolean learn = logEntry.type == "dev" || logEntry.type == "app"
        List<String> learned = learn && name ? [name, bridge] : [bridge]
        if (registerNames(rt, learned)) views.learned = true
        learned.each { String n -> if (markSeen(seen, n, today)) views.learned = true }
        Map<String, String> extra = [:]   // placeholders for names the full list had no room for
        bridge = shownName(aliases, bridge, rt.salt as String, extra)
        if (learn) name = shownName(aliases, name, rt.salt as String, extra)
        List<String> order = nameOrder(aliases)
        Map<String, String> all = aliases
        if (extra) {
            all = new HashMap<String, String>(aliases)
            all.putAll(extra)
            order = orderNames(all)
        }
        msg = maskIdentifiers(aliasNames(msg, order, all))
    }
    Map v = [bridge: bridge, name: name, msg: msg]
    views[key] = v
    return v
}

// Runs on the drain thread only. Dedupe and the rate limit were applied when the entry was queued;
// a limited line only counts in its incident, and is masked only if that sends a notice or keeps its text.
private void executeOutputs(Map item, Map filter, Map views, Map rt, Map<String, StringBuilder> rows, boolean limited = false) {
    Map logEntry = item.entry as Map
    String bridgeDni = item.bridgeDni as String
    String f = "f:${filter.id}:".toString()

    Map once = [:]
    Closure<String> format = {
        if (once.text == null) {
            // The app's own log line is the sent text: another hub's Log Monitor can read this log.
            Map w = entryView(logEntry, bridgeDni, filter.hidePrivate as boolean, views, rt)
            once.text = "[${w.bridge}/${logEntry.type}/${logEntry.level}] ${w.name}: ${w.msg}".toString()
            logInfo "${filter.label}: ${once.text}"
        }
        return once.text as String
    }
    if (!limited) format()   // logs the line
    notifyLine(item, filter, logEntry, bridgeDni, format, rt)
    if (limited) return
    Map v = entryView(logEntry, bridgeDni, filter.hidePrivate as boolean, views, rt)
    String bridgeLabel = v.bridge

    // Log file: rows are collected and each file is rewritten once per drain pass
    if (filter.outputLog && filter.logFile) {
        String timestamp = new Date(item.at as long).format("yyyy-MM-dd HH:mm:ss")
        String line = "${timestamp},${bridgeLabel},${logEntry.type},${logEntry.level},${csvField(v.name as String)},${csvField(v.msg as String)}\n"
        StringBuilder sb = rows.computeIfAbsent(filter.logFile as String, { String x -> new StringBuilder() } as java.util.function.Function)
        sb.append(line)
        count(f + "fileRows")
        // One pass holds at most the file's size: rows past it would be cut by the write anyway.
        int maxKb = settings.logFileMaxKb != null ? settings.logFileMaxKb as int : DEFAULT_LOG_FILE_KB
        long cut = trimRows(sb, maxKb * 1024)
        if (cut) {
            count("file:${filter.logFile}:rows".toString(), cut)
            count("file:${filter.logFile}:cutBySize".toString(), cut)
        }
    }

    // HTTP POST
    String httpUrl = filter.outputHttp ? filterHttpUrl(filter) : null
    if (httpUrl && httpPaused(rt, httpUrlKey(filter))) {
        count(f + "postPaused")
        logNet "HTTP POST for ${filter.label} skipped: URL paused after failures"
    } else if (httpUrl) {
        try {
            Map postParams = [
                uri: httpUrl,
                contentType: "application/json",
                body: [
                    filter: filter.label,
                    bridge: bridgeLabel,
                    type:   logEntry.type,
                    level:  logEntry.level,
                    name:   v.name,
                    msg:    v.msg,
                    id:     logEntry.id,
                    time:   logEntry.time
                ],
                timeout: 5
            ]
            asynchttpPost("httpPostCallback", postParams, [url: httpUrlKey(filter), shown: filter.httpUrlShown ?: maskUrl(httpUrl), filterId: filter.id?.toString()])
            count(f + "postIssued")
        } catch (Exception e) {
            count(f + "postThrew")
            // A URISyntaxException quotes the whole URL.
            logNet "HTTP POST error for ${filter.label}: ${maskSecrets(e.message)}"
        }
    }
}

// The notification output: never for a log line that came from a notification device. A failed
// send (e.g. the notifier is offline) logs an error, which would match and re-notify, feeding
// itself into a storm. The log/HTTP outputs don't loop, so they still run for such entries.
private void notifyLine(Map item, Map filter, Map logEntry, String bridgeDni, Closure<String> format, Map rt) {
    String f = "f:${filter.id}:".toString()
    if (!filter.outputNotify || !filter.notifySettingsKey) {
        count(f + "notifyOff")
        return
    }
    boolean local = isLocalBridge((state.bridges ?: []) as List<Map>, bridgeDni, location.hub.localIP as String)
    if (notifyLoopLine(logEntry, local, local ? currentNotifyDeviceIds() : null, local ? null : peersFor(bridgeDni))) {
        count(f + "loopGuarded")
        return
    }
    long at = item.at as long
    String key = "${filter.id}|${fingerprint(bridgeDni, logEntry)}".toString()
    Map step = incidentStep(rt.incidents as Map, key, filter.id, at, remindMinutes(filter) * 60000L, format)
    switch (step.action) {
        case "notify":
            if (remindMinutes(filter) > 0) rt.incChanged = true
            count(f + (sendNotice(rt, filter, noticeText(filter.label as String, format())) ? "sent" : "held"))
            break
        case "remind":
            rt.incChanged = true
            count(f + (sendNotice(rt, filter, reminderText(filter.label as String, step, format(), at, location.timeZone)) ? "sent" : "held"))
            break
        default:
            count(f + "merged")
            rt.incTouched = true
            logDebug "${filter.label}: repeat ${step.count} of an open incident, not notified"
    }
}

// Sends one notification to the filter's devices, or holds it for the next summary when the
// hour's budget is used up. Summaries themselves are never held. Drain thread only.
// True when sent, false when held. "delivered" counts the calls made: an exception inside the
// notification device's driver stays in that driver, so the app cannot tell a failed send.
private boolean sendNotice(Map rt, Map filter, String text, boolean summary = false) {
    long t = now()
    int budget = settings.notifyBudget != null ? settings.notifyBudget as int : DEFAULT_NOTIFY_BUDGET
    List<Long> sent = rt.sent as List<Long>
    rt.notifyChanged = true
    if (!summary && budgetFull(sent, t, budget)) {
        Map held = rt.held as Map
        if (held.isEmpty()) rt.digestAt = t + DIGEST_INTERVAL_MS
        Map h = (held[filter.id.toString()] ?: [counts: new LinkedHashMap<String, Integer>(), dropped: 0]) as Map
        holdText(h, filter.label as String, text)
        held[filter.id.toString()] = h
        logDebug "${filter.label}: notification held, ${budget} already sent this hour"
        return false
    }
    sent << t
    List devices = settings[filter.notifySettingsKey] ?: []
    devices.each { dev ->
        try {
            dev.deviceNotification(text)
            count("f:${filter.id}:delivered".toString())
        } catch (Exception e) {
            // Only the call itself failing gets here, not the driver's send.
            if (warnDue(LOSS_WARNED, "${app.id}:notify:${filter.id}".toString(), t, PATTERN_WARN_INTERVAL_MS)) {
                logWarn "${filter.label}: a notification to ${dev} failed: ${maskSecrets(e.message)}"
            }
        }
    }
    if (summary) count("f:${filter.id}:summaries".toString())
    return true
}

// Outside the filters' budget: a bridge sends at most one a day while its login is rejected.
private void sendBridgeNotice(String dni, Map n) {
    String text = bridgeLoginText(bridgeLabelForDni(dni), n, now(), location.timeZone)
    List devices = settings.bridgeNotifyDevices ?: []
    if (text == null || !devices) return
    devices.each { dev ->
        try {
            dev.deviceNotification(text)
        } catch (Exception e) {
            logWarn "A bridge login notification to ${dev} failed: ${maskSecrets(e.message)}"
        }
    }
}

// Once a minute on the drain thread: ends idle incidents with a last notice, and sends the
// summaries of held notifications when they are due.
private void incidentTick(Map rt, List<Map> filters) {
    long t = now()
    TimeZone tz = location.timeZone
    Map<String, Map> byId = filters.collectEntries { Map f -> [(f.id?.toString()): f] }
    Map r = endIdle(rt.incidents as Map, t, { Object id ->
        Map f = byId[id?.toString()]
        (f?.outputNotify && remindMinutes(f) > 0) ? quietMinutes(f) * 60000L : null
    })
    if (r.changed) rt.incChanged = true
    (r.ended as List<Map>).each { Map inc ->
        Map f = byId[inc.filterId as String]
        if (f && sendNotice(rt, f, endedText(f.label as String, inc, t, tz))) count("f:${f.id}:lastNotices".toString())
    }
    Map held = rt.held as Map
    if (held && t >= (rt.digestAt as long)) {
        int budget = settings.notifyBudget != null ? settings.notifyBudget as int : DEFAULT_NOTIFY_BUDGET
        held.each { String id, Map h ->
            Map f = byId[id]
            if (f) sendNotice(rt, f, digestText(f.label as String, h.counts as Map<String, Integer>, h.dropped as int, budget), true)
        }
        held.clear()
        rt.notifyChanged = true
    }
    List<Long> sent = rt.sent as List<Long>
    int before = sent.size()
    budgetFull(sent, t, 0)   // drops send times older than an hour
    if (sent.size() != before) rt.notifyChanged = true
}

// Failed POSTs back off per URL so a dead or overloaded endpoint (e.g. a cloud
// relay URL) isn't hit at the full per-filter rate. 401/403/404/410 won't fix
// themselves: POSTs stop until a filter using the URL is saved again.
// Callbacks run concurrently, so the result goes to the drain thread, which owns the backoff.
void httpPostCallback(resp, data) {
    int status = resp.getStatus()
    boolean ok = !resp.hasError() && status >= 200 && status < 300
    if (data?.filterId != null) count("f:${data.filterId}:${ok ? 'postOk' : 'postFailed'}".toString())
    String reason = ok ? null : (resp.hasError() ? "HTTP ${status}: ${maskSecrets(resp.getErrorMessage())}" : "HTTP ${status}")
    queueWork([kind: "post", url: data?.url as String, shown: data?.shown as String, status: status, ok: ok, reason: reason,
               retryAfter: ok ? null : retryAfterSeconds(resp)])
    drain()
}

// r: the results for one URL merged by mergePostResult. The last one decides: a success clears the
// backoff, a failure adds every failure since the drain last looked.
private void recordPostResult(Map rt, Map r) {
    String url = r.url as String    // the ciphertext, which keys the backoff
    Map all = rt.backoff as Map
    if (r.lastOk) {
        if (url) all.remove(url)
        return
    }
    if (!url) {
        logWarn "HTTP POST failed: ${r.reason}${(r.failed as int) > 1 ? " (${r.failed} failures)" : ""}"
        return
    }
    Map b = (all[url] ?: [failures: 0]) as Map
    b.failures = (b.failures as int) + (r.failed as int)
    if (r.stop) {
        b.stopped = true
        logWarn "HTTP POST to ${r.shown} failed (${r.reason}); POSTs to this URL stopped until a filter using it is saved again"
    } else {
        long delayMs = Math.min(1L << Math.min((b.failures as int) - 1, 6), (long) HTTP_MAX_BACKOFF_MIN) * 60000L
        Long retryAfter = r.retryAfter as Long
        if (retryAfter) delayMs = Math.max(delayMs, retryAfter * 1000L)
        b.until = now() + delayMs
        logWarn "HTTP POST to ${r.shown} failed (${r.reason}); pausing POSTs to this URL for ${delayMs.intdiv(1000L)} s (failure ${b.failures})"
    }
    all[url] = b
}

private boolean httpPaused(Map rt, String url) {
    Map b = (rt.backoff as Map)[url] as Map
    if (!b) return false
    return b.stopped || now() < ((b.until ?: 0) as long)
}

private Long retryAfterSeconds(resp) {
    try {
        String v = resp.getHeaders()?.find { k, val -> (k as String)?.equalsIgnoreCase("Retry-After") }?.value as String
        return v?.trim()?.isLong() ? v.trim().toLong() : null
    } catch (Exception e) {
        return null
    }
}

// ============================================================================
// Masking
// ============================================================================
// Everything from here to "End of masking" is static, so tests/test-masking.groovy runs it off
// the hub. Shown forms follow ARCHITECTURE.md "Secrets: storage and display": a token or key
// keeps its last 4 characters after bullets; a password, PIN or Basic credential is bullets only.

@Field static final String DOT = "•"
@Field static final String BULLETS = "••••••••"

// A key whose value is a secret, and keys that only describe one (tokenExpiry, authUrl).
@Field static final Pattern SECRET_KEY = ~/(?i)token|passw|passphrase|secret|credential|cookie|bearer|auth(?!or(?!ization))|api_?key|private_?key|signature|[a-z_]key$|^(?:pin|pass|pwd|key|sig)$/
@Field static final Pattern META_KEY = ~/(?i)(?:error|errors|message|msg|status|url|uri|enabled|failed|expiry|expires|expires_?in|type|count|time|date|name|label|title|description|hint|scope|\.(?:py|sh|md|json|groovy|html|js|txt))$/
@Field static final Pattern PASSWORD_KEY = ~/(?i)passw|passphrase|pwd|^pin$|pin_?code|^pass$/
// Source code next to a secret-looking key, not a value: a call or a dotted property path.
@Field static final Pattern CODE_REF = ~/^[A-Za-z_][\w.]*\(|^[A-Za-z_]+(?:\.[A-Za-z_]+)+$/
@Field static final List<String> AUTH_SCHEMES = ["basic", "bearer", "digest", "token", "negotiate"]

@Field static final Pattern PEM_BEGIN = ~/-----BEGIN (?:[A-Z]+ )?PRIVATE KEY-----/
@Field static final Pattern PEM_END = ~/-----END (?:[A-Z]+ )?PRIVATE KEY-----/
@Field static final Pattern PEM_BODY = ~/[A-Za-z0-9+\/=]{16,}/
@Field static final Pattern AUTH_SCHEME = ~/(?i)\b(?:proxy-)?authorization["']?\s*[=:]\s*["']?(basic|bearer|digest|token|negotiate)\s+([^\s"',;)\]}<>]+)/
@Field static final Pattern AUTH_BARE = ~/(?i)\b(?:proxy-)?authorization["']?\s*[=:]\s*["']?(?!(?:basic|bearer|digest|token|negotiate)\b)([^\s&"',;)\]}<>]{4,})/
@Field static final Pattern BEARER = ~/(?i)\bbearer\s+([\w.~+\/=-]{8,})/
@Field static final Pattern URL_IN_TEXT = ~/(?i)\b[a-z][a-z0-9+.-]*:\/\/[^\s<>"'`)\]}]+/
@Field static final Pattern JWT = ~/\beyJ[\w-]{8,}\.[\w-]{8,}\.[\w-]{8,}/
// Hubitat's access tokens are UUIDs, so a bare UUID is treated as one.
@Field static final Pattern UUID_IN_TEXT = ~/(?<![\w•-])[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?![\w-])/
// [pattern, key group, value group, quoted]: "key": "value", key: 'value', key=value / key: value.
@Field static final List<List> KEY_VALUE = [
    [~/(["'])([A-Za-z_][A-Za-z0-9_.-]*)\1\s*:\s*(["'])((?:\\.|(?!\3)[^\\])*+)\3/, 2, 4, true],
    [~/(?<![A-Za-z0-9_"'])([A-Za-z_][A-Za-z0-9_.-]*)\s*[:=]\s*(["'])((?:\\.|(?!\2)[^\\])*+)\2/, 1, 3, true],
    [~/(?<![A-Za-z0-9_"'])([A-Za-z_][A-Za-z0-9_.-]*)(?:=|:[ \t]*)([^\s"',;&\]\)}<>]+)/, 1, 2, false],
    // Prose, no separator: API key 'value', password "value" (Pushover Notifications logs its keys so).
    // The key's words are joined with "_" before the secret-name test.
    [~/(?i)(?<![A-Za-z0-9_"'])((?:[A-Za-z]+[ \t]+)?(?:key|token|password|passphrase|secret))[ \t]+(["'])((?:\\.|(?!\2)[^\\])*+)\2/, 1, 3, true]
]

// Identifiers, masked only for a filter that hides private details.
@Field static final Pattern EMAIL = ~/\b[\w.+-]+@[\w-]+(?:\.[\w-]+)+\b/
@Field static final Pattern MAC = ~/(?<![0-9A-Fa-f])(?<![0-9A-Fa-f]{2}[:-])(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}(?![0-9A-Fa-f]|[:-][0-9A-Fa-f])/
@Field static final Pattern MAC_KEYED = ~/(?i)\bmac(?:\s*address)?["']?\s*[=:]\s*["']?([0-9a-f]{12})\b/
@Field static final Pattern EUI64 = ~/(?<![0-9A-Fa-f])(?<![0-9A-Fa-f]{2}:)(?:[0-9A-Fa-f]{2}:){7}[0-9A-Fa-f]{2}(?![0-9A-Fa-f]|:[0-9A-Fa-f])/
@Field static final Pattern EUI64_PACKED = ~/(?<![0-9A-Za-z])[0-9A-F]{16}(?![0-9A-Za-z])/
@Field static final Pattern IPV6 = ~/(?<![\w:.])(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}(?![\w:.])/
@Field static final Pattern IPV4_HEX = ~/(?i)\bip["']?\s*[=:]\s*["']?([0-9a-f]{8})\b/
@Field static final Pattern IPV4 = ~/(?<![\d.])(?:25[0-5]|2[0-4]\d|1?\d?\d)(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}(?![\d.])/
@Field static final Pattern PHONE = ~/(?<![\w+])(?:\+?1[ .-]?)?\(?[2-9]\d{2}\)?[ .-]\d{3}[ .-]\d{4}(?!\d)/
@Field static final Pattern GEO_KEYED = ~/(?i)\b(?:lat(?:itude)?|lon(?:gitude)?|lng)["']?\s*[=:]\s*["']?(-?\d{1,3}\.\d{2,})/
@Field static final Pattern GEO_PAIR = ~/(?<![\d.])-?\d{1,2}\.\d{3,},\s*-?\d{1,3}\.\d{3,}(?![\d.])/
@Field static final Pattern SERIAL = ~/(?i)\b(?:serial(?:\s*(?:number|no))?|s\/n|sn)["']?\s*[=:]\s*["']?([\w-]{4,})/
@Field static final Pattern SSID = ~/(?i)\b(?:ssid|wifi\s*name|network\s*name)["']?\s*[=:]\s*["']?([^\s,;"'<>]{1,32})/
@Field static final Pattern ZWAVE_HOME_ID = ~/(?i)\bhome\s*id["']?\s*[=:]\s*["']?((?:0x)?[0-9a-f]{8})\b/
@Field static final Pattern MDNS_HOST = ~/(?i)\b(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+local\b/

// Name aliases, as Hub Inspector makes them.
@Field static final List<String> ADJECTIVES = ['amber','azure','brave','brisk','bronze','calm','clever','coral','crimson','dapper','eager','fierce','frosty','gentle','glossy','golden','grand','hardy','hidden','humble','icy','indigo','jolly','keen','lively','lucky','merry','misty','mossy','noble','olive','plucky','quiet','rapid','rosy','rustic','sandy','silent','silver','sleek','smooth','snowy','solid','spry','stormy','sturdy','sunny','swift','tame','tidy','vivid','warm','wild','witty','zesty']
@Field static final List<String> NOUNS = ['acorn','badger','beacon','beetle','bramble','canyon','cedar','cliff','comet','cricket','dahlia','delta','ember','falcon','ferret','finch','garnet','geode','glade','harbor','heron','iris','jade','kestrel','lagoon','lichen','lotus','marble','meadow','mesa','moss','newt','onyx','opal','otter','pebble','plume','quartz','quill','raven','reef','river','sage','shoal','silt','slate','spark','spruce','sumac','thistle','tundra','vale','vine','weave','willow','yarrow']

static String tokenMask(String v) {
    return v.length() >= 16 ? BULLETS + v.substring(v.length() - 4) : BULLETS
}

static boolean isSecretName(String key) {
    return key && SECRET_KEY.matcher(key).find() && !META_KEY.matcher(key).find()
}

// Each span is [start, end, replacement]; one that overlaps an earlier span is dropped.
static boolean addSpan(List<List> spans, int start, int end, String shown) {
    if (start >= end || spans.any { List sp -> start < (sp[1] as int) && (sp[0] as int) < end }) return false
    spans << [start, end, shown]
    return true
}

static String applySpans(String s, List<List> spans) {
    if (!spans) return s
    StringBuilder out = new StringBuilder()
    int i = 0
    spans.sort { List sp -> sp[0] as int }.each { List sp ->
        out.append(s, i, sp[0] as int).append(sp[2] as String)
        i = sp[1] as int
    }
    return out.append(s, i, s.length()).toString()
}

static boolean secretValue(String key, String val, boolean quoted) {
    if (!isSecretName(key) || val == null || val.contains(DOT)) return false
    if (val.length() < (PASSWORD_KEY.matcher(key).find() ? 3 : 6)) return false
    String low = val.trim().toLowerCase()
    if (low in ["true", "false", "null", "none"] || low in AUTH_SCHEMES || val.contains('${')) return false
    return quoted || !CODE_REF.matcher(val.replaceAll(/[`'.,:;!?]+$/, "")).find()
}

// Secrets in free text: private key bodies, Authorization credentials, URL credentials and
// webhook keys (maskUrl), JWTs, values of secret-named keys, and bare UUIDs.
static String maskSecrets(String s) {
    if (!s) return s
    List<List> spans = []
    Matcher m = PEM_BEGIN.matcher(s)
    while (m.find()) {
        Matcher end = PEM_END.matcher(s)
        Matcher body = PEM_BODY.matcher(s).region(m.end(), end.find(m.end()) ? end.start() : s.length())
        while (body.find()) addSpan(spans, body.start(), body.end(), BULLETS)
    }
    m = AUTH_SCHEME.matcher(s)
    while (m.find()) {
        boolean token = m.group(1).toLowerCase() in ["bearer", "token"]
        addSpan(spans, m.start(2), m.end(2), token ? tokenMask(m.group(2)) : BULLETS)
    }
    m = AUTH_BARE.matcher(s)
    while (m.find()) addSpan(spans, m.start(1), m.end(1), BULLETS)
    m = BEARER.matcher(s)
    while (m.find()) addSpan(spans, m.start(1), m.end(1), tokenMask(m.group(1)))
    m = URL_IN_TEXT.matcher(s)
    while (m.find()) {
        String url = m.group().replaceAll(/[.,;:!?]+$/, "")
        String shown = maskUrl(url)
        if (shown != url) addSpan(spans, m.start(), m.start() + url.length(), shown)
    }
    m = JWT.matcher(s)
    while (m.find()) addSpan(spans, m.start(), m.end(), tokenMask(m.group()))
    KEY_VALUE.each { List kv ->
        Pattern p = kv[0] as Pattern
        int kg = kv[1] as int, vg = kv[2] as int
        Matcher mm = p.matcher(s)
        int pos = 0
        // A match that isn't a secret is searched again from inside its value: a URL first
        // matches as key "https" and would step over its ?access_token=.
        while (pos < s.length() && mm.find(pos)) {
            String key = mm.group(kg).replaceAll(/[ \t]+/, "_"), val = mm.group(vg)
            if (secretValue(key, val, kv[3] as boolean) &&
                    addSpan(spans, mm.start(vg), mm.end(vg), PASSWORD_KEY.matcher(key).find() ? BULLETS : tokenMask(val))) {
                pos = mm.end()
            } else {
                pos = Math.max(mm.start() + 1, mm.start(vg))
            }
        }
    }
    m = UUID_IN_TEXT.matcher(s)
    while (m.find()) addSpan(spans, m.start(), m.end(), tokenMask(m.group()))
    return applySpans(s, spans)
}

// The URL as pages and logs show it: the password in user:pass@ as bullets, the value of a
// query or fragment parameter whose name reads as a credential, and a path segment that looks
// generated (16+ letters, digits, - or _, mixing letters and digits), which is where Slack,
// IFTTT and Home Assistant webhooks keep their key. The rest stays readable.
static String maskUrl(String url) {
    String rest = url ?: ""
    String fragment = null
    int hash = rest.indexOf('#')
    if (hash >= 0) { fragment = rest.substring(hash + 1); rest = rest.substring(0, hash) }
    String query = null
    int q = rest.indexOf('?')
    if (q >= 0) { query = rest.substring(q + 1); rest = rest.substring(0, q) }
    Matcher m = rest =~ /^([A-Za-z][A-Za-z0-9+.-]*:\/\/)(?:([^\/@:]*):[^\/@]*@)?([^\/]*)(.*)$/
    if (!m.find()) return "(URL)"
    String path = m.group(4).split("/", -1).collect { String seg ->
        (seg.length() >= 16 && seg ==~ /[A-Za-z0-9_-]+/ && seg ==~ /.*[A-Za-z].*/ && seg ==~ /.*[0-9].*/) ? tokenMask(seg) : seg
    }.join("/")
    String out = m.group(1) + (m.group(2) != null ? m.group(2) + ":" + BULLETS + "@" : "") + m.group(3) + path
    if (query != null) out += "?" + maskParams(query)
    if (fragment != null) out += "#" + (fragment.contains("=") ? maskParams(fragment) : fragment)
    return out
}

static String maskParams(String params) {
    return params.split("&", -1).collect { String pair ->
        int eq = pair.indexOf('=')
        String name = eq >= 0 ? pair.substring(0, eq) : pair
        String value = eq >= 0 ? pair.substring(eq + 1) : ""
        if (!value || !isSecretName(name) || value.contains(DOT) || value ==~ /(?i)true|false|yes|no|on|off|\d{1,3}/) return pair
        return name + "=" + (PASSWORD_KEY.matcher(name).find() ? BULLETS : tokenMask(value))
    }.join("&")
}

// Identifiers, in the forms the log-scan masking uses: the part that still helps
// troubleshooting stays (an IP's first and last octet, a MAC's vendor prefix).
static String maskIdentifiers(String s) {
    if (!s) return s
    List<List> spans = []
    Closure<Void> scan = { Pattern p, int g, Closure<String> shown ->
        Matcher m = p.matcher(s)
        while (m.find()) {
            int a = m.start(g), b = m.end(g)
            if ((a > 0 && s.charAt(a - 1) == DOT as char) || (b < s.length() && s.charAt(b) == DOT as char)) continue
            String r = shown(m.group(g))
            if (r != null) addSpan(spans, a, b, r)
        }
    }
    scan(EMAIL, 0) { String v -> int at = v.indexOf('@'); v.substring(0, 1) + DOT * 3 + v.substring(at) }
    scan(MAC, 0) { String v -> maskHexId(v) }
    scan(MAC_KEYED, 1) { String v -> maskHexId(v) }
    scan(EUI64, 0) { String v -> maskHexId(v) }
    scan(EUI64_PACKED, 0) { String v -> maskHexId(v) }
    scan(IPV6, 0) { String v -> maskIpv6(v) }
    scan(IPV4_HEX, 1) { String v -> maskIpv4((0..3).collect { Integer.parseInt(v.substring(it * 2, it * 2 + 2), 16) }.join(".")) }
    scan(IPV4, 0) { String v -> maskIpv4(v) }
    scan(PHONE, 0) { String v -> String d = v.replaceAll(/\D/, ""); DOT * (d.length() - 2) + d.substring(d.length() - 2) }
    scan(GEO_KEYED, 1) { String v -> roundCoordinates(v) }
    scan(GEO_PAIR, 0) { String v -> roundCoordinates(v) }
    scan(SERIAL, 1) { String v -> DOT * 4 + v.substring(v.length() - (v.length() >= 12 ? 4 : 2)) }
    scan(SSID, 1) { String v -> BULLETS }
    scan(ZWAVE_HOME_ID, 1) { String v -> BULLETS }
    scan(MDNS_HOST, 0) { String v -> DOT * 4 + ".local" }
    return applySpans(s, spans)
}

// Vendor prefix and last byte: 34:E1:D1:••:••:18.
static String maskHexId(String v) {
    String h = v.replaceAll(/[^0-9A-Fa-f]/, "").toUpperCase()
    List<String> b = (0..<(h.length().intdiv(2))).collect { int i -> h.substring(i * 2, i * 2 + 2) }
    return (b.take(3) + [DOT * 2] * (b.size() - 4) + [b[-1]]).join(":")
}

// Private: first and last octet. Public: first octet. Loopback, link-local, multicast,
// documentation and reserved addresses, and firmware builds (2.5.2.129), stay as they are.
static String maskIpv4(String ip) {
    if (ip ==~ /2\.\d\.\d\.\d+/) return null
    List<Integer> o = ip.tokenize(".").collect { it as int }
    int a = o[0], b = o[1]
    if (a == 0 || a == 127 || a >= 224 || (a == 169 && b == 254) ||
            ip.startsWith("192.0.2.") || ip.startsWith("198.51.100.") || ip.startsWith("203.0.113.")) return null
    boolean priv = a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168) || (a == 100 && b >= 64 && b <= 127)
    return priv ? "${a}.${DOT}.${DOT}.${o[3]}" : "${a}.${DOT}.${DOT}.${DOT}"
}

static String maskIpv6(String v) {
    String low = v.toLowerCase()
    if (!(low =~ /[0-9a-f]{3,}/) || low.indexOf("::") != low.lastIndexOf("::")) return null
    List<String> groups = low.split(":", -1) as List
    if (groups.any { it.length() > 4 } || (!low.contains("::") && groups.size() != 8)) return null
    String first = groups.find { it } ?: ""
    if (low.startsWith("fe8") || low.startsWith("fe9") || low.startsWith("fea") || low.startsWith("feb") ||
            low.startsWith("ff") || low.startsWith("2001:db8:") || low in ["::1", "::"]) return null
    if (low.startsWith("fc") || low.startsWith("fd")) return "${first}:${DOT}${DOT}${DOT}:${groups[-1]}"
    return "${first}:${DOT}${DOT}${DOT}"
}

// One decimal, about 10 km.
static String roundCoordinates(String v) {
    return v.replaceAll(/-?\d+\.\d+/) { String n -> String.valueOf(Math.round((n as double) * 10) / 10.0d) }
}

// Replaces each registered name, longest first, where it stands as a whole word.
static String aliasNames(String s, List<String> order, Map<String, String> aliases) {
    if (!s || !order) return s
    List<List> spans = []
    order.each { String n ->
        int i = s.indexOf(n)
        while (i >= 0) {
            int e = i + n.length()
            if ((i == 0 || !Character.isLetterOrDigit(s.charAt(i - 1))) &&
                    (e == s.length() || !Character.isLetterOrDigit(s.charAt(e)))) {
                addSpan(spans, i, e, aliases[n])
            }
            i = s.indexOf(n, i + 1)
        }
    }
    return applySpans(s, spans)
}

// Names that get replaced in text, longest first. A name mapped to itself is never replaced,
// nor is one under 3 characters.
static List<String> orderNames(Map<String, String> aliases) {
    return aliases.findAll { k, v -> k.length() >= 3 && k != v }.keySet().sort { a, b -> b.length() <=> a.length() ?: a <=> b }
}

// A stable adjective-noun alias, mixed with the install's salt so it can't be worked out from a
// guessed name. Same hash and collision walk as Hub Inspector.
static String newAlias(String name, String salt, Set<String> used) {
    String s = salt ? salt + "\u0000" + name : name
    int hv = (int) 2166136261L
    for (char c : s.toCharArray()) {
        hv ^= (int) c
        hv *= 16777619
    }
    long u = hv & 0xffffffffL
    int ai = (int) (u % ADJECTIVES.size()), ni = (int) ((u >>> 8) % NOUNS.size())
    String a = null
    for (int t = 0; t < ADJECTIVES.size() * NOUNS.size(); t++) {
        a = ADJECTIVES[ai] + "-" + NOUNS[ni]
        if (!used.contains(a)) return a
        ni++
        if (ni >= NOUNS.size()) { ni = 0; ai = (ai + 1) % ADJECTIVES.size() }
    }
    return a + "-" + used.size()
}

// End of masking

// ============================================================================
// Name aliases
// ============================================================================

// The list keeps the names on the local hub (its device, room, app and mode names, read at each save
// and daily) and the names a log line showed within NAME_KEEP_DAYS; the daily read drops the rest, such
// as a renamed device's old name. A name that finds the list full is never sent as it is: it gets a
// placeholder made from a salted hash, in the name field and in the message.
// Everything from here to "End of name aliases" is static, so tests/test-aliases.groovy runs it off the hub.

@Field static final int MAX_NAMES = 2000
@Field static final int NAME_KEEP_DAYS = 30
// What one daily read of the local hub is made of; the cleanup runs once all of them have arrived.
@Field static final List<String> SEED_PARTS = ["base", "devices", "apps"]
// Generic names that would only make messages harder to read if replaced.
@Field static final List<String> GENERIC_NAMES = ["Home", "Hubitat", "Hub", "Local Hub"]

// Adds the names not known yet, on the drain thread. A name in skip (a driver or app type name,
// a mode) maps to itself and is never replaced. True when a name was added; rt.namesFull is set
// when the list had no room for one.
static boolean registerNames(Map rt, Collection names, Collection skip = []) {
    Map<String, String> aliases = rt.aliases as Map<String, String>
    Set<String> used = null
    boolean added = false
    names.each { n ->
        String k = n as String
        if (!k || aliases.containsKey(k)) return
        if (aliases.size() >= MAX_NAMES) { rt.namesFull = true; return }
        if (k in skip || k in GENERIC_NAMES) {
            aliases[k] = k
        } else {
            if (used == null) used = new HashSet<String>(aliases.values())
            String a = newAlias(k, rt.salt as String, used)
            used << a
            aliases[k] = a
        }
        added = true
    }
    return added
}

// The name as outputs show it: its alias, the name itself when it maps to itself, or, when the list had
// no room for it, a placeholder, which is also put in extra so the message gets it too. Never the name.
static String shownName(Map<String, String> aliases, String name, String salt, Map<String, String> extra) {
    if (!name) return name
    String a = aliases[name]
    if (a != null) return a
    String p = placeholderAlias(name, salt)
    extra[name] = p
    return p
}

// "name-" and 8 hex digits of a salted SHA-256: stable for a name on an install, and unlike the
// adjective-noun aliases it needs no list.
static String placeholderAlias(String name, String salt) {
    byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(((salt ?: "") + "\u0000" + name).getBytes("UTF-8"))
    return "name-" + (0..<4).collect { int i -> String.format("%02x", d[i] & 0xff) }.join()
}

// Records that a log line showed the name today. True when that changed the record, which is then saved.
static boolean markSeen(Map<String, Integer> seen, String name, int day) {
    if (!name) return false
    Integer last = seen[name]
    if (last != null && last >= day) return false
    seen[name] = day
    return true
}

// Collects one part of a read of the local hub's names (see SEED_PARTS) into s; a part from another
// read starts over. True once the read has every part.
static boolean seedPart(Map s, Object round, String part, Collection names) {
    if (s.round != round) {
        s.clear()
        s.round = round
        s.parts = new HashSet<String>()
        s.names = new HashSet<String>()
    }
    (s.parts as Set) << part
    (s.names as Set).addAll((names ?: []).findAll { it }.collect { it as String })
    return (s.parts as Set).containsAll(SEED_PARTS)
}

// Drops the names that are not on the local hub (current) and that no log line showed within
// NAME_KEEP_DAYS, and their records. Returns how many went.
static int pruneNames(Map<String, String> aliases, Map<String, Integer> seen, Set<String> current, int today) {
    int before = aliases.size()
    aliases.keySet().removeIf { String n -> !current.contains(n) && ((seen[n] ?: Integer.MIN_VALUE) as int) < today - NAME_KEEP_DAYS }
    seen.keySet().removeIf { String n -> !aliases.containsKey(n) }
    return before - aliases.size()
}

// End of name aliases

private List<String> nameOrder(Map<String, String> aliases) {
    String key = "${app.id}:${aliases.size()}"
    List<String> order = NAME_ORDER.get(key)
    if (order == null) {
        NAME_ORDER.keySet().removeIf { it.startsWith("${app.id}:") }
        order = orderNames(aliases)
        NAME_ORDER.put(key, order)
    }
    return order
}

// Names come from the log entries themselves, and from the local hub's device and app lists so
// a name is replaced in another app's message before its own device or app has logged.
// A read whose device or app list fails drops nothing: the cleanup needs all three parts of one read.
void seedNames() {
    String round = now().toString()   // a String: the callback data comes back through JSON
    List<String> modes = location.modes*.name
    queueWork([kind: "names", names: modes + [location.name, location.hub.name] + (state.bridges ?: []).collect { it.label },
               skip: modes, seed: round, part: "base"])
    drain()
    asynchttpGet("seedDevicesCallback", [uri: "http://127.0.0.1:8080", path: "/hub2/devicesList", timeout: 30], [round: round])
    asynchttpGet("seedAppsCallback", [uri: "http://127.0.0.1:8080", path: "/hub2/appsList", timeout: 30], [round: round])
}

void seedDevicesCallback(resp, data) {
    if (resp.hasError() || resp.getStatus() != 200) {
        logWarn "Device list for name aliases unavailable: HTTP ${resp.getStatus()}"
        return
    }
    List names = [], skip = []
    try {
        collectDeviceNames((resp.getJson()?.devices ?: []) as List, names, skip)
    } catch (Exception e) {
        logWarn "Device list for name aliases unreadable: ${e.message}"
        return
    }
    queueWork([kind: "names", names: skip + names, skip: skip, seed: data?.round, part: "devices"])
    drain()
    logDebug "Name aliases: ${names.size()} device and room names read"
}

private void collectDeviceNames(List nodes, List names, List skip) {
    nodes.each { Map node ->
        Map d = (node.data ?: [:]) as Map
        [d.name, d.secondaryName].each { String n -> if (n) (n == d.type ? skip : names) << n }
        if (d.roomName) names << d.roomName
        collectDeviceNames((node.children ?: []) as List, names, skip)
    }
}

void seedAppsCallback(resp, data) {
    if (resp.hasError() || resp.getStatus() != 200) {
        logWarn "App list for name aliases unavailable: HTTP ${resp.getStatus()}"
        return
    }
    Map<String, String> typeNames = [:]
    List names = [], skip = []
    try {
        Map json = resp.getJson() as Map
        ((json.systemAppTypes ?: []) + (json.userAppTypes ?: [])).each { Map t -> typeNames[t.id as String] = t.name as String }
        skip = typeNames.values() as List
        collectAppNames((json.apps ?: []) as List, typeNames, names, skip)
    } catch (Exception e) {
        logWarn "App list for name aliases unreadable: ${e.message}"
        return
    }
    queueWork([kind: "names", names: skip + names, skip: skip, seed: data?.round, part: "apps"])
    drain()
    logDebug "Name aliases: ${names.size()} app names read"
}

// An app label can carry HTML, such as a paused badge; the log shows the text.
private void collectAppNames(List nodes, Map<String, String> typeNames, List names, List skip) {
    nodes.each { Map node ->
        Map d = (node.data ?: [:]) as Map
        String n = (d.name as String ?: "").replaceAll(/<[^>]*>/, "").trim()
        if (n) (n == typeNames[d.appTypeId as String] ? skip : names) << n
        collectAppNames((node.children ?: []) as List, typeNames, names, skip)
    }
}

// The filter's POST URL: plain with encryptSecrets off, else decrypted once per stored ciphertext.
private String filterHttpUrl(Map filter) {
    if (filter.httpUrl) return filter.httpUrl as String
    String enc = filter.httpUrlEnc as String
    if (!enc) return null
    String key = "${app.id}:${enc}".toString()
    List<String> hit = SECRET_CACHE.get(key)
    if (hit != null) return hit[1]
    String plain = null
    try {
        plain = decrypt(enc)
    } catch (Exception ignored) {
        // The hub returns null for another hub's ciphertext; a JDK cipher throws instead
    }
    if (!plain) {
        logWarn "${filter.label}: the stored POST URL can't be read, as after a hub restore; enter it again"
        return null
    }
    SECRET_CACHE.put(key, [enc, plain])
    return plain
}

// File Manager has no append: the file is read, the rows added, the oldest rows cut past the size
// limit, and the whole file written again. A file that could not be read is never written over.
private void appendToFile(Map rt, String fileName, String data) {
    String c = "file:${fileName}:".toString()
    long rows = rowCount(data)
    count(c + "rows", rows)
    byte[] bytes = null
    String err = null
    try {
        bytes = downloadHubFile(fileName)
    } catch (Exception e) {
        err = e.toString()
    }
    String read = classifyFileRead(err, bytes)
    if (read == "failed") {
        fileLoss(rt, fileName, "the file could not be read, so it was left as it was (${maskSecrets(err)})")
        count(c + "lostReadFailed", rows)
        return
    }
    int maxKb = settings.logFileMaxKb != null ? settings.logFileMaxKb as int : DEFAULT_LOG_FILE_KB
    String existing = read == "content" ? new String(bytes, "UTF-8") : ""
    // The end of what this app last wrote, in memory: a file that no longer ends with it was written
    // by something else, and one of the two writers loses rows (the last upload wins).
    Map tails = (rt.fileTails ?: (rt.fileTails = new ConcurrentHashMap<String, String>())) as Map
    String other = read == "content" ? otherWriter(existing, tails[fileName] as String) : null
    if (other) fileShared(rt, fileName, other)
    String out = keepTail(existing, data, maxKb * 1024)
    try {
        uploadHubFile(fileName, out.getBytes("UTF-8"))
        tails[fileName] = out.length() > FILE_TAIL_CHARS ? out.substring(out.length() - FILE_TAIL_CHARS) : out
        long kept = out.length() >= data.length() ? rows : rowCount(out)
        count(c + "written", kept)
        if (kept < rows) count(c + "cutBySize", rows - kept)
    } catch (Exception e) {
        tails.remove(fileName)
        fileLoss(rt, fileName, "the write failed (${maskSecrets(e.message)})")
        count(c + "lostWriteFailed", rows)
    }
}

static long rowCount(String s) {
    long n = 0L
    for (int i = s.indexOf('\n'); i >= 0; i = s.indexOf('\n', i + 1)) n++
    return n
}

private void fileShared(Map rt, String fileName, String kind) {
    Map shared = (rt.fileShared ?: (rt.fileShared = new ConcurrentHashMap<String, Map>())) as Map
    long n = ((shared[fileName] as Map)?.count ?: 0L) as long
    shared[fileName] = [count: n + 1, at: now(), kind: kind]
    if (warnDue(LOSS_WARNED, "${app.id}:shared:${fileName}".toString(), now(), PATTERN_WARN_INTERVAL_MS)) {
        logWarn "Log file ${fileName} is written by something else too (${kind == 'replaced' ? 'rows this app wrote are gone' : 'rows were added after this app\'s'}); two writers of one file lose rows"
    }
}

private void fileLoss(Map rt, String fileName, String reason) {
    Map errors = rt.fileErrors as Map
    long n = ((errors[fileName] as Map)?.count ?: 0L) as long
    errors[fileName] = [count: n + 1, at: now(), reason: reason]
    if (warnDue(LOSS_WARNED, "${app.id}:file:${fileName}".toString(), now(), PATTERN_WARN_INTERVAL_MS)) {
        logWarn "Log file ${fileName}: rows lost, ${reason}"
    }
}

// ============================================================================
// Rate Limit Reset
// ============================================================================

void resetRateLimitCounters() {
    if (state.version != CODE_VERSION) migrateFilters()
    checkVersion()
    (state.filters ?: []).each { Map filter ->
        EVENTS_THIS_MINUTE.get(filterKey(filter))?.set(0)
    }
    queueWork([kind: "tick"])
    drain()
}

private List<String> openIncidentLines(Map incidents, List<Map> filters) {
    return incidentLines(incidents, filters, now(), location.timeZone)
}

// ============================================================================
// UI Helpers
// ============================================================================

// True when the filter reads from one bridge and that bridge no longer exists.
static boolean missingBridge(List<Map> bridges, Map filter) {
    String dni = filter.bridgeDni as String
    return dni && !(bridges ?: []).any { Map b -> b.dni == dni }
}

private String bridgeLabelForDni(String dni) {
    if (!dni) return "all"
    Map br = (state.bridges ?: []).find { it.dni == dni }
    return br?.label ?: dni
}

@CompileStatic
private static String buildTypesSummary(Map filter) {
    List<String> types = []
    if (filter.monitorDev as boolean) types.add("dev")
    if (filter.monitorApp as boolean) types.add("app")
    if (filter.monitorSys as boolean) types.add("sys")
    return types.join("+")
}

@CompileStatic
private static String buildOutputsSummary(Map filter) {
    List<String> outputs = []
    if (filter.outputNotify) outputs.add("notify")
    if (filter.outputLog) outputs.add("file: " + (filter.logFile as String))
    if (filter.outputHttp) outputs.add("POST" + (filter.httpUrlShown ? " " + (filter.httpUrlShown as String) : ""))
    String hidden = filter.hidePrivate ? " (private details hidden)" : ""
    return outputs.size() > 0 ? "-> " + outputs.join(", ") + hidden : "-> (no outputs)"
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

// Reads a file result as content, absent (nothing to lose, start a new file) or failed (the
// file may exist, so nothing may be written over it). errorClass is the exception's toString() (class name first),
// null when the call returned. A missing file throws NoSuchFileException or returns null
// depending on firmware; a busy file throws AccessDeniedException.
static String classifyFileRead(String errorClass, byte[] bytes) {
    if (errorClass == null) return (bytes == null || bytes.length == 0) ? "absent" : "content"
    return errorClass.startsWith("java.nio.file.NoSuchFileException") ? "absent" : "failed"
}

// Unset counts as on: an install saved before the setting existed keeps encrypting
boolean secretsEncrypted() {
    return settings?.encryptSecrets != false
}

// The description for the app's encryptSecrets input
String encryptSecretsHelp() {
    return "Encrypted secrets can be read only on this hub. When moving to another hub, leave this on and enter " +
        "them again there: a backup made with it off holds them in plain text. To carry them over instead, turn " +
        "this off and save, back up, restore the backup on the new hub, then turn it back on. With it off, the " +
        "secrets show in this app's settings and state and in hub backups."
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
        String typed = setting ? settings?."${setting}"?.toString() : null
        if (encrypting) {
            String plain = typed ?: (setting ? null : state[name] as String)
            if (plain) writeSecret(name, plain)
            if (typed) app.removeSetting(setting)
            return
        }
        if (state[encName] == null) return
        String plain = typed ?: readSecret(name)
        if (!plain) return
        if (setting) {
            if (!typed) app.updateSetting(setting, [value: plain, type: "password"])
        } else {
            state[name] = plain
        }
        state.remove(encName)
        SECRET_CACHE.remove("${app.id}:${name}".toString())
    }
}

// The secret in clear: a value typed in its setting, else the stored one, else null. A ciphertext that
// can't be decrypted (made on another hub, say) is kept, since the failure may be temporary. The cache holds
// it with a null plaintext, so it counts as not stored until a reboot or a code save, which tries it again.
// A decrypt() that throws is not cached: the next read tries again
String readSecret(String name, String setting = null) {
    String typed = setting ? settings?."${setting}"?.toString() : null
    if (typed) return typed
    if (!setting && state[name] != null) return state[name] as String
    String encName = "${name}Enc".toString()
    String enc = state[encName] as String
    if (!enc) return null
    String key = "${app.id}:${name}".toString()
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

// Whether a secret is typed or stored, without decrypting it. One that failed to decrypt doesn't count
boolean hasSecret(String name, String setting = null) {
    if (setting && settings?."${setting}") return true
    if (!setting && state[name] != null) return true
    String enc = state["${name}Enc".toString()] as String
    if (!enc) return false
    List<String> hit = SECRET_CACHE.get("${app?.id}:${name}".toString())
    return hit == null || hit[0] != enc || hit[1] != null
}

// Stores a secret received from a service the way the current mode keeps it; null or empty clears it
void writeSecret(String name, String plain) {
    String key = "${app.id}:${name}".toString()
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

// For uninstalled(): drops every cached plaintext of this app
void forgetSecrets() {
    SECRET_CACHE.keySet().removeIf { String k -> k.startsWith("${app.id}:".toString()) }
}
