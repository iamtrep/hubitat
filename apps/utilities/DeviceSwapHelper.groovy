// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

import com.hubitat.app.DeviceWrapper
import groovy.transform.Field

@Field static final String CODE_VERSION = "0.5.11"
@Field static final String BASE_URL = "http://127.0.0.1:8080"
// File Manager file with one line per input each swap or undo changed.
@Field static final String AUDIT_FILE = "device_swap_audit.txt"
// Parent of the mobile dashboards the hub generates per room and for "All Devices".
@Field static final String DASHBOARD_PARENT_TYPE = "Easy Mobile Dashboard Parent"
// App types whose device inputs live on wizard pages reachable only with parameters.
@Field static final List<String> NO_PAGE_WALK_TYPES = ["Rule-", "Button Rule-", "webCoRE"]
// How app types that hold devices outside their settings and state reference them.
@Field static final Map<String,String> REFERENCE_BY_APP_TYPE = [
    "Visual Rule Builder 1.0": "A Visual Rules Builder rule document",
    "webCoRE Piston": "A webCoRE piston",
    "HomeKit Bridge": "HomeKit Bridge's own device selection",
    "MQTT Export Integration (beta)": "MQTT Export's own device selection",
    "AI (MCP) Connector Integration": "The AI connector's own device selection",
]
// Dashboards whose tiles hold device ids of their own.
@Field static final List<String> TILE_DASHBOARD_TYPES = ["Dashboard", "Easy Dashboard"]

definition(
    name: "Device Swap Helper",
    namespace: "iamtrep",
    author: "pj",
    description: "Swap a device in every app that uses it",
    menu: "Apps", // new in platform 2.5.0
    category: "Utility",
    singleInstance: true,
    installOnOpen: true, // installed when first opened, so leaving without Done keeps it
    singleThreaded: true, // one run at a time, so two audit-log appends never overlap
    iconUrl: "",
    iconX2Url: "",
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/utilities/DeviceSwapHelper.groovy"
)

preferences {
    page(name: "mainPage")
    page(name: "undoConfirmPage")
    page(name: "previewPage")
    page(name: "confirmSwapPage")
    page(name: "resultsPage")
    page(name: "nativeSwapPage")
    page(name: "nativeUndoPage")
    page(name: "nativeCheckPage")
}

// ---- Page 1: Device Selection ----

Map mainPage(Map params = null) {
    // An undo confirmed on undoConfirmPage arrives here with its single-use token.
    if (consumeConfirmToken("undo", params) == "act") performUndo()
    // Clear scan/results state when returning to main page
    state.remove("pendingScan")
    state.remove("swapResults")
    state.remove("swapSelections")
    state.remove("showPerInput")
    state.remove("scanCache")
    // A hub swap shown or sent without a check is settled now; an unused one is deleted.
    // One whose devices could not be read is kept, so the check can read them again.
    Map fin = nativeFinalize()
    if (!fin?.pending) {
        nativeDiscard()
        state.remove("native")
    }

    dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
        if (fin?.pending) section {
            paragraph rawHtml: true, msgBox("warn", "Last swap not checked", fin.message as String)
            href "nativeCheckPage", title: "Check the result", description: ""
        }
        Map lastSwap = state.lastSwap as Map
        List<Map> lastUndo = state.lastUndo as List<Map>
        if (lastSwap || lastUndo) section {
            if (lastSwap?.method == "native") {
                paragraph rawHtml: true, msgBox("info", "Last swap",
                    "${hubSwapName([api: lastSwap.api ?: 'app'])} swapped ${esc(lastSwap.sourceLabel as String)} (${lastSwap.sourceId}) and ${esc(lastSwap.targetLabel as String)} (${lastSwap.targetId}) in all apps.")
                href "nativeUndoPage", title: "Undo: swap them back",
                    description: useSwapApi() ? "Asks for confirmation, then swaps them back" : "Opens the hub's swap page with the same two devices"
            } else if (lastSwap) {
                int successCount = (lastSwap.results as List)?.count { (it as Map).success } ?: 0
                paragraph rawHtml: true, msgBox("info", "Last swap",
                    "Replaced ${esc((lastSwap.sourceLabel ?: 'device ' + lastSwap.sourceId) as String)} with ${esc((lastSwap.targetLabel ?: 'device ' + lastSwap.targetId) as String)} in ${plural(successCount, 'app input')}.")
                href "undoConfirmPage", title: "Undo: put the inputs back",
                    description: "Asks for confirmation, then gives each input its devices from before the swap"
            }
            if (lastUndo) {
                boolean allOk = lastUndo.every { (it as Map).success }
                paragraph rawHtml: true, msgBox(allOk ? "success" : "warn", allOk ? "Undone" : "Undo incomplete",
                    "<ul>" + lastUndo.collect { Map r -> "<li>${r.success ? tone('success', '&#10003;') : tone('danger', '&#10007;')} ${esc(r.appLabel as String)}: ${esc(r.inputName as String)}: ${esc(r.message as String)}</li>" }.join("") + "</ul>")
            }
        }

        section("Devices") {
            input "sourceDevice", "capability.*",
                title: "Device to replace",
                required: false, multiple: false, submitOnChange: true
            input "targetDevice", "capability.*",
                title: "Replacement device",
                required: false, multiple: false, submitOnChange: true
            if (sourceDevice || targetDevice) paragraph rawHtml: true, pairHtml(sourceDevice, targetDevice)
        }

        if (sourceDevice && targetDevice && sourceDevice.id != targetDevice.id) {
            section {
                href name: "dshGoScan", page: "previewPage", title: "Find apps and preview the swap",
                    description: "Lists every app that uses ${sourceDevice.displayName} and how each swap would go"
            }
        }

        section("Options", hideable: true, hidden: true) {
            input "forceLoopback", "bool",
                title: "Find apps with the slower loopback method instead of the platform API (for testing)",
                defaultValue: false, required: false
            if (swapApiAvailable()) {
                input "forceLegacySwap", "bool",
                    title: "Swap through the hub's older Swap Apps Device app instead of Swap Device (for testing)",
                    defaultValue: false, required: false
            }
        }

        section("Logging", hideable: true, hidden: true) {
            input "txtEnable", "bool",
                title: "Enable info logging",
                defaultValue: true
            input "debugEnable", "bool",
                title: "Enable debug logging",
                defaultValue: false, submitOnChange: true
            if (debugEnable) {
                input "traceEnable", "bool",
                    title: "Enable trace logging",
                    defaultValue: false
            }
        }
        section {
            paragraph rawHtml: true, pageCss() + "<div class='dsh-note'>Version ${CODE_VERSION} · <a href='/local/${AUDIT_FILE}' target='_blank'>Audit log</a> of every swap and undo (File Manager: ${AUDIT_FILE})</div>"
        }
    }
}

// Confirms an undo of the last per-input swap. Its Undo link carries a single-use token to the
// main page, which undoes only the first time it sees that token.
Map undoConfirmPage(Map params = null) {
    Map lastSwap = state.lastSwap as Map
    List<Map> rows = ((lastSwap?.results ?: []) as List<Map>).findAll { (it as Map).success }
    dynamicPage(name: "undoConfirmPage", title: "Undo the last swap?") {
        section(sectionClass: "swap-confirm") {
            hideDoneButton()
            if (!lastSwap || lastSwap.method == "native" || !rows) {
                paragraph rawHtml: true, pageCss() + "Nothing to undo."
                href "mainPage", title: "Back to the devices", description: ""
                return
            }
            paragraph rawHtml: true, pageCss() + "Each of these inputs gets back the devices it held before the swap. " +
                "An input that changed since then is left alone and reported." +
                "<ul>" + rows.collect { Map r -> "<li>${esc(r.appLabel as String)}: ${esc(r.inputName as String)}</li>" }.join("") + "</ul>" +
                "<div class='dsh-note'>Each app's settings are saved, so each one runs its updated().</div>"
            href name: "dshGoUndo", page: "mainPage", title: "Undo", description: "", width: 4,
                params: [token: issueConfirmToken("undo")]
            href name: "dshCancelUndo", page: "mainPage", title: "Cancel", description: "", width: 4
        }
    }
}

// ---- Page 2: Scan & Preview ----

Map previewPage(Map params = null) {
    // The scan runs as a background job so the page can say so instead of rendering blank for
    // seconds; the page refreshes itself until the job has stored its result.
    boolean scanning = sourceDevice && targetDevice && sourceDevice.id != targetDevice.id &&
        !scanReady(sourceDevice.id as int, targetDevice.id as int)
    if (scanning) startScan(sourceDevice.id as int, targetDevice.id as int)
    dynamicPage(name: "previewPage", title: "Preview", refreshInterval: scanning ? 2 : -1) {
        section {
            paragraph rawHtml: true, pageCss()
            href "mainPage", title: "Back to the devices", description: "", width: 8
            input "refreshScan", "button", title: "Scan again", width: 4, inputClass: "app-ui-button"
        }
        if (!sourceDevice || !targetDevice) {
            section { paragraph "Select both devices first." }
            return
        }
        if (sourceDevice.id == targetDevice.id) {
            section { paragraph rawHtml: true, msgBox("error", "Same device twice", "Go back and pick a different replacement.") }
            return
        }

        int sourceId = sourceDevice.id as int
        int targetId = targetDevice.id as int

        section {
            paragraph rawHtml: true, pairHtml(sourceDevice, targetDevice)
        }

        if (scanning) {
            section { paragraph rawHtml: true, msgBox("info", "Scan in progress", "Reading the apps that use ${esc(sourceDevice.displayName as String)}; this page updates by itself.") }
            return
        }
        Map scan = ((state.scanCache as Map)?.result ?: [:]) as Map
        if (scan.error) {
            section { paragraph rawHtml: true, msgBox("error", "Scan failed", scan.error as String) }
            return
        }
        if (scan.loopbackReason) {
            section { paragraph rawHtml: true, msgBox("warn", "Slower scan", "Using the loopback method (${scan.loopbackReason}). Mobile dashboards are not shown.") }
        }
        List<Map> swappable = (scan.swappable ?: []) as List<Map>
        List<Map> manual = (scan.manual ?: []) as List<Map>
        List<Map> unmatched = (scan.unmatched ?: []) as List<Map>
        List<Map> dashboards = (scan.dashboards ?: []) as List<Map>
        Set<String> allSubscribedAttrs = ((scan.allSubscribedAttrs ?: []) as List<String>) as Set<String>
        section {
            paragraph rawHtml: true, "<div class='dsh-note'>Scanned ${plural(scan.appCount as int, 'app')} in ${String.format('%.1f', ((scan.ms ?: 0) as long) / 1000.0)} s.</div>"
        }
        if (!swappable && !manual && !unmatched && !dashboards) {
            section {
                paragraph rawHtml: true, msgBox("info", "Nothing to swap", "No app uses ${esc(sourceDevice.displayName as String)}.")
            }
            state.pendingScan = []
            return
        }

        // When the hub's swap can do it, the per-input swap is folded behind a button: it can leave
        // per-device settings behind (Mode Switches), and the hub's swap cannot.
        boolean nativeOk = nativeSwapSection(sourceId, targetId, allSubscribedAttrs)
        if (nativeOk && !state.showPerInput) {
            usageSection(swappable, manual, unmatched, dashboards)
            section("Or swap only some apps") {
                paragraph "The per-input swap changes the device in selected app inputs only. It is for swapping in some apps and not others. " +
                    "It can't reach inputs on sub-pages, and an app that keeps per-device settings in its own data may lose them."
                input "showPerInput", "button", title: "Show the per-input swap", inputClass: "app-ui-button"
            }
            state.pendingScan = []
            return
        }

        if (swappable) {
            // Initialize selection state for new scans
            if (state.swapSelections == null) {
                state.swapSelections = [:]
            }
            Map initSel = (state.swapSelections ?: [:]) as Map
            swappable.each { Map entry ->
                String key = selKey(entry)
                if (entry.capBlock) {
                    initSel[key] = "off"
                } else if (!initSel.containsKey(key)) {
                    boolean hasWarnings = entry.capWarning || entry.targetWarning || entry.singleSelectWarning || entry.stateWarning || entry.tileWarning
                    initSel[key] = hasWarnings ? "off" : "on"
                }
            }
            state.swapSelections = initSel

            String X = "<i class='he-checkbox-checked'></i>"
            String O = "<i class='he-checkbox-unchecked'></i>"

            section("Swap per app input (${swappable.size()})") {
                List<List<String>> rows = swappable.collect { Map entry ->
                    List<String> entryWarnings = []
                    if (entry.capBlock) entryWarnings << tone("danger", "Can't swap: ${entry.capBlock}")
                    [entry.capWarning, entry.targetWarning, entry.singleSelectWarning, entry.stateWarning, entry.tileWarning].each {
                        if (it) entryWarnings << tone("warning", it)
                    }
                    List<String> attrs = (entry.subscribedAttrs ?: []) as List<String>
                    boolean selected = state.swapSelections[selKey(entry)] != "off"
                    [entry.capBlock ? muted("-") : buttonLink("btnSwapSel:${selKey(entry)}", selected ? X : O),
                     appLink(entry), entry.appType as String,
                     "<a href='${entry.pageDeepLink}' target='_blank'>main page</a>",
                     entry.inputName as String, entry.inputType as String,
                     attrs ? attrs.join(", ") : muted("-"),
                     entryWarnings ? entryWarnings.join("<br>") : tone("success", "&#10003;")] as List<String>
                }
                paragraph rawHtml: true, dshTable(["Swap", "App", "Type", "Page", "Input", "Capability", "Subscriptions", "Warnings"], rows, [0])
            }
        }

        if (manual) {
            section("Change by hand (${manual.size()})") {
                paragraph "These inputs live on sub-pages or in app state that the per-input swap can't safely write to. Use <b>Edit</b> to open the right page: set the input to <b>${esc(targetDevice.displayName as String)}</b> (ID ${targetId}) and remove <b>${esc(sourceDevice.displayName as String)}</b> (ID ${sourceId})."
                List<List<String>> rows = manual.collect { Map entry ->
                    List<String> attrs = (entry.subscribedAttrs ?: []) as List<String>
                    List currentIds = (entry.currentDeviceIds ?: []) as List
                    String currentCell = currentIds ? currentIds.collect { id ->
                        ((id as int) == sourceId) ? "<b>${tone('danger', id)}</b>" : id.toString()
                    }.join(", ") : muted("-")
                    [appLink(entry), entry.appType as String, (entry.homePage ?: '(unknown)') as String, entry.inputName as String,
                     entry.inputType as String, currentCell, attrs ? attrs.join(", ") : muted("-"), entry.reason as String,
                     "<a href='${entry.pageDeepLink}' target='_blank' class='p-button p-button-sm p-button-outlined no-underline'>Edit &rarr;</a>"] as List<String>
                }
                paragraph rawHtml: true, dshTable(["App", "Type", "Page", "Input", "Capability", "Current devices", "Subscriptions", "Reason", "Edit"], rows, [8])
            }
        }

        if (unmatched) {
            section("Other apps using ${sourceDevice.displayName} (${unmatched.size()})") {
                paragraph "The hub lists these apps as using <b>${esc(sourceDevice.displayName as String)}</b>, but the scan can't read how they reference it, so it can't change it. Open each app and replace the device by hand, or use ${hubSwapName()}."
                List<List<String>> rows = unmatched.collect { Map entry ->
                    [entry.appLabel as String, entry.appType as String, entry.reason as String,
                     "<a href='/installedapp/configure/${entry.appId}' target='_blank'>Open &rarr;</a>"] as List<String>
                }
                paragraph rawHtml: true, dshTable(["App", "Type", "Why", "Open"], rows, [3])
            }
        }

        if (dashboards) {
            section("Mobile dashboards (${dashboards.size()})") {
                String links = dashboards.sort { it.label }.collect { Map d ->
                    "<a href='/installedapp/configure/${d.id}' target='_blank'>${esc(d.label as String)}</a>"
                }.join(", ")
                paragraph "Showing ${esc(sourceDevice.displayName as String)}: ${links}"
                paragraph dashboardAdvice(sourceDevice.getRoomName(), targetDevice.getRoomName(),
                                          targetDevice.displayName as String, targetId as Long)
            }
        }

        if (swappable) {
            // Store indexed entries so resultsPage can filter by selection
            swappable.each { Map entry -> entry.key = selKey(entry) }
            state.pendingScan = swappable

            Map selections = state.swapSelections ?: [:]
            int selectedCount = swappable.count { Map entry ->
                selections[entry.key] != "off"
            }
            if (selectedCount > 0) {
                section {
                    href name: "dshGoReview", page: "confirmSwapPage", title: "Review the swap…",
                        description: "Replace ${sourceDevice.displayName} with ${targetDevice.displayName} in ${selectedCount} of ${plural(swappable.size(), 'input')}"
                }
            }
        } else {
            state.pendingScan = []
        }
    }
}

// True when `value` holds `id` as a whole number ("618" in ["618","620"] or {618=...}, not in "6180").
private boolean mentionsId(Object value, int id) {
    return value != null && (value.toString() =~ /(?<![0-9])${id}(?![0-9])/).find()
}

// For an app the hub lists as using the device but with no capability input holding it: where the
// scan does see the device's id, or what kind of reference the app type uses.
private String describeReference(Map statusData, int sourceId, String appType) {
    List<String> found = []
    ((statusData.appSettings ?: []) as List).each { setting ->
        Map s = setting as Map
        String type = (s.type ?: "") as String
        boolean holds = ((s.deviceIdsForDeviceList ?: []) as List).any { (it as int) == sourceId } || mentionsId(s.value, sourceId)
        if (!holds) return
        found << (type.startsWith("device.")
            ? "driver-specific picker ${s.name} (${type}), which the per-input swap doesn't write"
            : "setting ${s.name} (${type ?: 'untyped'}), which the per-input swap doesn't write")
    }
    List<String> stateKeys = ((statusData.appState ?: []) as List).findAll { entry ->
        Map e = entry as Map
        mentionsId(e.name, sourceId) || mentionsId(e.value, sourceId)
    }.collect { (it as Map).name as String }
    if (stateKeys) found << "the app's own data (${stateKeys.join(', ')})"
    if (found) return "Holds it in ${found.join('; ')}"
    String byType = REFERENCE_BY_APP_TYPE[appType]
    return byType ?: "The scan doesn't see where this app holds it"
}

private List<String> capabilityNames(DeviceWrapper device) {
    return device.getCapabilities().collect { it.name as String }.unique().sort()
}

// Whether the hub lists the device under an input's capability type: true, false, or null when it
// can't tell. A comma-separated type returns the devices that have any one of them.
private Boolean hasInputCapability(int deviceId, String capType) {
    if (!capType?.startsWith("capability.") || capType == "capability.*") return true
    try {
        List devices = null
        httpGet("${BASE_URL}/device/listJson?capability=${capType}") { response ->
            if (response.status == 200) devices = response.data as List
        }
        return devices == null ? null : devices.any { (it.id as int) == deviceId }
    } catch (Exception e) {
        logDebug "Could not check ${capType}: ${e.message}"
        return null
    }
}

private String capabilityRefusal(String capType) {
    return "${targetDevice.displayName} doesn't have ${capType.split(',').join(' or ')}, which this input needs"
}

// Read-only list of every app using the source and where it holds it, shown when the per-input
// swap is folded away: the usage information stays visible whichever swap the user picks.
private void usageSection(List<Map> swappable, List<Map> manual, List<Map> unmatched, List<Map> dashboards) {
    List<List<String>> rows = []
    swappable.each { Map e ->
        List<String> w = [e.capBlock ? "Can't swap: ${e.capBlock}" : null, e.capWarning, e.targetWarning, e.stateWarning, e.tileWarning].findAll { it } as List<String>
        rows << [appLink(e), e.appType, "input ${e.inputName} (main page)", ((e.subscribedAttrs ?: []) as List).join(", "),
                 w ? tone("warning", w.join("<br>")) : ""] as List<String>
    }
    manual.each { Map e ->
        rows << [appLink(e), e.appType, "input ${e.inputName} (${e.homePage ?: 'page unknown'})", ((e.subscribedAttrs ?: []) as List).join(", "), esc(e.reason as String)] as List<String>
    }
    unmatched.each { Map e ->
        rows << ["<a href='/installedapp/configure/${e.appId}' target='_blank'>${esc(e.appLabel as String)}</a>", e.appType, "used (per the hub); how isn't visible to the scan", "", esc(e.reason as String)] as List<String>
    }
    dashboards.each { Map d ->
        rows << ["<a href='/installedapp/configure/${d.id}' target='_blank'>${esc(d.label as String)}</a>", "Mobile dashboard", "lists devices by room", "", ""] as List<String>
    }
    section("Apps using ${esc(sourceDevice.displayName as String)} (${rows.size()})") {
        paragraph rawHtml: true, dshTable(["App", "Type", "Where", "Subscribes to", "Notes"], rows)
    }
}

private String appLink(Map e) {
    return "<a href='/installedapp/configure/${e.appId}' target='_blank'>${esc(e.appLabel as String)}</a>"
}

// Scans the apps the hub lists as using the source. The result is cached per device pair, since
// every checkbox click re-renders the preview; Refresh Scan, a swap or the main page clears it.
private Map scanApps(int sourceId, int targetId) {
    long t0 = now()
    Map src = referenceSource()
    List<Map> appsUsing = appsUsing(sourceId as Long, src)
    if (appsUsing == null) return [error: "Could not read which apps use ${sourceDevice.displayName}; see the logs."]

    // This app's own instances hold both devices in their pickers; leftovers of the type do too.
    appsUsing = appsUsing.findAll { (it.id as Long) != (app.id as Long) && it.type != app.getName() }
    List<Map> dashboards = appsUsing.findAll { it.dashboard }
    appsUsing = appsUsing.findAll { !it.dashboard }

    List<Map> swappable = []
    List<Map> manual = []
    List<Map> unmatched = []   // apps the hub lists as using the source with no device input the scan reads
    Set<String> allSubscribedAttrs = [] as Set<String>
    Map<String,Boolean> capOk = [:]   // per input type: does the target have it (null: unknown)

    appsUsing.each { Map appRef ->
        int appId = appRef.id as int
        String appLabel = (appRef.label ?: "App ${appId}") as String
        String appType = (appRef.type ?: "") as String

        // Get statusJson for device input details
        Map statusData = null
        try {
            httpGet("${BASE_URL}/installedapp/statusJson/${appId}") { response ->
                if (response.status == 200) {
                    statusData = response.data as Map
                }
            }
        } catch (Exception e) {
            logWarn "Error fetching statusJson for app ${appId}: ${e.message}"
        }
        if (!statusData) {
            unmatched << [appId: appId, appLabel: appLabel, appType: appType, reason: "Could not read the app's settings"]
            return
        }

        // Extract subscribed attributes for the source device
        List eventSubs = (statusData.eventSubscriptions ?: []) as List
        List<String> subscribedAttrs = eventSubs.findAll { sub ->
            Map s = sub as Map
            (s.typeId as int) == sourceId && s.type == "DEVICE"
        }.collect { sub ->
            (sub as Map).name as String
        }.unique().sort()
        allSubscribedAttrs.addAll(subscribedAttrs)

        // Scan appSettings for device inputs containing source ID
        List appSettings = (statusData.appSettings ?: []) as List
        List<Map> matchingInputs = []
        appSettings.each { setting ->
            Map s = setting as Map
            String type = (s.type ?: "") as String
            if (!type.startsWith("capability.")) return
            List deviceIds = (s.deviceIdsForDeviceList ?: []) as List
            boolean hasSource = deviceIds.any { (it as int) == sourceId }
            if (hasSource) {
                matchingInputs << [
                    name: s.name as String,
                    type: type,
                    multiple: s.multiple as boolean,
                    deviceIds: deviceIds.collect { it as int }
                ]
            }
        }

        if (!matchingInputs) {
            unmatched << [appId: appId, appLabel: appLabel, appType: appType,
                          reason: describeReference(statusData, sourceId, appType)]
            return
        }

        // Check app state for source device ID references
        boolean stateHasDeviceRef = ((statusData.appState ?: []) as List).any { entry ->
            Map e = entry as Map
            mentionsId(e.name, sourceId) || mentionsId(e.value, sourceId)
        }

        // Walk the app's full page graph so we can locate each input's home page.
        // Wizard-style apps keep their devices on pages that open only with parameters, so a
        // walk renders several pages and never finds them; skip it for those types.
        boolean wizard = NO_PAGE_WALK_TYPES.any { String prefix -> appType.startsWith(prefix) }
        Map<String,Map> pageGraph = wizard ? [:] : discoverPageGraph(appId, matchingInputs.collect { it.name as String } as Set<String>)

        matchingInputs.each { Map inputMatch ->
            String inputName = inputMatch.name
            Map loc = locateInputPage(pageGraph, inputName)
            String homePage = loc.page as String
            List<String> homeBreadcrumbs = (loc.breadcrumbs ?: []) as List<String>
            boolean isOnMainPage = (homePage == "mainPage")

            // Capability compatibility, checked for the rows the per-input swap can write. The hub
            // saves any device into any input, so a target without the capability is refused here.
            String capWarning = null
            String capBlock = null
            String capType = inputMatch.type as String
            if (isOnMainPage) {
                if (!capOk.containsKey(capType)) capOk[capType] = hasInputCapability(targetId, capType)
                if (capOk[capType] == null) capWarning = "Could not check that the target has ${capType}"
                else if (!capOk[capType]) capBlock = capabilityRefusal(capType)
            }

            // Check if target already present
            boolean targetAlreadyPresent = (inputMatch.deviceIds as List).any { (it as int) == targetId }
            String targetWarning = targetAlreadyPresent ? "Target already in this input; swap will just remove source" : null

            // Single-select warning
            String singleSelectWarning = !(inputMatch.multiple as boolean) ? "Single-device input" : null

            // App state warning
            // Some apps keep per-device settings in their own data, keyed by device id (Mode Switches'
            // per-mode table). Those stay with the old id and the new device starts blank; others
            // (Room Lighting) rebuild them on save. Which one an app does can't be read from outside.
            String stateWarning = stateHasDeviceRef
                ? "The app's own data mentions this device's id. If it holds per-device settings, the new device starts without them: check the app after swapping, or use ${hubSwapName()}"
                : null

            // Dashboard tiles keep the old device id when only the dashboard's device list changes.
            String tileWarning = appType in TILE_DASHBOARD_TYPES
                ? "Tiles on this dashboard keep pointing at ${sourceDevice.displayName}; use ${hubSwapName()}, or re-pick the tiles after swapping"
                : null

            // Deeplink straight to the page that holds this input (mainPage if unknown)
            String pageForLink = homePage ?: "mainPage"
            String pageDeepLink = "/installedapp/configure/${appId}/${pageForLink}"

            Map entry = [
                appId: appId,
                appLabel: appLabel,
                appType: appType,
                inputName: inputName,
                inputType: capType,
                multiple: inputMatch.multiple,
                currentDeviceIds: inputMatch.deviceIds,
                targetAlreadyPresent: targetAlreadyPresent,
                subscribedAttrs: subscribedAttrs,
                capWarning: capWarning,
                capBlock: capBlock,
                targetWarning: targetWarning,
                singleSelectWarning: singleSelectWarning,
                stateWarning: stateWarning,
                tileWarning: tileWarning,
                homePage: homePage,
                homeBreadcrumbs: homeBreadcrumbs,
                pageDeepLink: pageDeepLink
            ]

            if (isOnMainPage) {
                swappable << entry
            } else {
                entry.reason = homePage
                    ? "On sub-page ${homePage}, which the per-input swap can't write; use Edit"
                    : (appRef.disabled
                        ? "The app is disabled, so its page shows no inputs; enable it to swap automatically, or edit it by hand"
                        : (wizard
                            ? "This app keeps its devices on wizard pages the scan can't open; edit the device in the app"
                            : "The scan can't find the page that holds this input; open the app to change it"))
                manual << entry
            }
        }
    }

    logDebug "Scan of ${appsUsing.size() + dashboards.size()} apps took ${now() - t0} ms"
    return [loopbackReason: src.loopback ? src.reason : null, swappable: swappable, manual: manual, unmatched: unmatched,
            dashboards: dashboards, allSubscribedAttrs: allSubscribedAttrs as List, appCount: appsUsing.size() + dashboards.size(),
            ms: now() - t0]
}

private boolean scanReady(int sourceId, int targetId) {
    return ((state.scanCache as Map)?.key) == "${sourceId}:${targetId}".toString()
}

// Starts the background scan for this pair unless one is already running (or ran into a timeout:
// a job that hasn't finished in two minutes is assumed dead and restarted).
private void startScan(int sourceId, int targetId) {
    String key = "${sourceId}:${targetId}"
    Map running = state.scanRunning as Map
    if (running?.key == key && now() - ((running.at ?: 0) as long) < 120000) return
    state.scanRunning = [key: key, at: now()]
    runInMillis(50, "backgroundScan")
}

void backgroundScan() {
    checkVersion()
    Map running = state.scanRunning as Map
    if (!running || !sourceDevice || !targetDevice) {
        state.remove("scanRunning")
        return
    }
    int sourceId = sourceDevice.id as int
    int targetId = targetDevice.id as int
    String key = "${sourceId}:${targetId}"
    if (running.key != key) {
        state.remove("scanRunning")
        return
    }
    Map result
    try {
        result = scanApps(sourceId, targetId)
    } catch (Exception e) {
        logError "Scan failed: ${e}"
        result = [error: "The scan failed (${e.message}); see the logs, then Refresh Scan."]
    }
    try {
        if (!result.error) nativePrepare("swap", sourceId, targetId)
    } catch (Exception e) {
        logWarn "Hub swap preparation failed: ${e}"
    }
    state.scanCache = [key: key, result: result]
    state.remove("scanRunning")
}

// ---- Page 3: Confirm, Execute & Report ----
// The confirm page's Swap link carries a single-use token to resultsPage, which swaps only the
// first time it sees that token. A refresh or a stale link shows the stored results instead.

Map confirmSwapPage(Map params = null) {
    List<Map> pending = selectedPending()
    dynamicPage(name: "confirmSwapPage", title: "Swap devices?") {
        section(sectionClass: "swap-confirm") {
            hideDoneButton()
            if (!pending) {
                paragraph rawHtml: true, pageCss() + "Nothing to swap. Go back and select at least one app."
                href "previewPage", title: "Back to the preview", description: ""
                return
            }
            paragraph rawHtml: true, pageCss() + backupBox()
            paragraph rawHtml: true, "${esc(sourceDevice.displayName as String)} (ID ${sourceDevice.id}) will be replaced by ${esc(targetDevice.displayName as String)} (ID ${targetDevice.id}) in:" +
                "<ul>" + pending.collect { Map e -> "<li>${esc(e.appLabel as String)}: ${esc(e.inputName as String)}</li>" }.join("") + "</ul>" +
                "<div class='dsh-note'>Each app's settings are saved, so each one runs its updated().</div>"
            href name: "dshGoSwapInputs", page: "resultsPage", title: "Swap in ${plural(pending.size(), 'input')}", description: "", width: 4,
                params: [token: issueConfirmToken("swap")]
            href name: "dshCancelSwap", page: "previewPage", title: "Cancel", description: "", width: 4
        }
    }
}

private String backupBox() {
    return msgBox("warn", "Back up first", "<a href='/hub/backup' target='_blank'>Create a local hub backup</a> before you swap.")
}

Map resultsPage(Map params) {
    String result = consumeConfirmToken("swap", params)
    if (result == "act") executeSwap()
    dynamicPage(name: "resultsPage", title: "Swap result", nextPage: "mainPage") {
        List<Map> results = (state.swapResults ?: []) as List<Map>
        if (result == "stale" || !results) {
            section {
                paragraph rawHtml: true, pageCss() + msgBox("info", "Nothing swapped", result == "stale" ? "This link was already used." : "Nothing was selected.")
                href "mainPage", title: "Back to the devices", description: ""
            }
            return
        }
        int ok = results.count { (it as Map).success } as int
        section {
            paragraph rawHtml: true, pageCss() + (ok == results.size()
                ? msgBox("success", "Swapped in ${plural(ok, 'input')}", "Each app was saved, then checked.")
                : msgBox(ok ? "warn" : "error", "Swapped in ${ok} of ${plural(results.size(), 'input')}", "See the details below. Undo is on the main page."))
            List<List<String>> rows = results.collect { Map r ->
                ["<a href='/installedapp/configure/${r.appId}' target='_blank'>${esc(r.appLabel as String)}</a>", esc(r.inputName as String),
                 (r.success as boolean) ? tone("success", "&#10003;") : tone("danger", "&#10007;"), esc(r.message as String)] as List<String>
            }
            paragraph rawHtml: true, dshTable(["App", "Input", "Status", "Details"], rows, [2])
            paragraph rawHtml: true, auditNote()
            href "mainPage", title: "Back to the devices", description: ""
        }
    }
}

private String auditNote() {
    String link = "<a href='/local/${AUDIT_FILE}' target='_blank'>audit log</a>"
    return state.auditError ? tone("warning", "Not written to the ${link}: ${state.auditError}") : "<div class='dsh-note'>Written to the ${link}.</div>"
}

private List<Map> selectedPending() {
    Map selections = state.swapSelections ?: [:]
    return ((state.pendingScan ?: []) as List<Map>).findAll { Map entry ->
        !entry.capBlock && selections[selKey(entry)] != "off"
    }
}

private void executeSwap() {
    List<Map> pending = selectedPending()
    int sourceId = sourceDevice.id as int
    int targetId = targetDevice.id as int
    logCmd "Swapping ${sourceId} → ${targetId} in ${pending.size()} input(s)"
    String devices = "${sourceDevice.displayName} (${sourceId}) -> ${targetDevice.displayName} (${targetId})"
    List<Map> results = []
    List<Map> done = []
    String auditError = null
    // Each input's audit line and undo row are written as soon as that input is swapped, so a render
    // cut short after k inputs still leaves a record of those k (the audit file survives it).
    pending.each { Map entry ->
        Map r = swapInput(entry, sourceId, targetId)
        results << r
        String err = appendAudit([auditLine("swap", devices, r)])
        if (err) auditError = err
        if (r.success) {
            done << r
            state.lastSwap = [
                sourceId: sourceId,
                targetId: targetId,
                sourceLabel: sourceDevice.displayName,
                targetLabel: targetDevice.displayName,
                results: done
            ]
            state.remove("lastUndo")
        }
    }
    state.auditError = auditError
    state.remove("scanCache")
    // The writes are done. An exception from here on would drop this render's state, so the checks
    // below cannot throw.
    try {
        checkApps(pending, results, targetId, sourceDevice.displayName as String)
    } catch (Exception e) {
        logWarn "Post-swap checks failed: ${e}"
    }
    state.remove("pendingScan")
    state.swapResults = results
}

// ---- Page styling ----
// Built on the hub's theme tokens and classes (hub-text-*, p-message, p-tag), so the pages follow
// its light and dark themes. Firmware before 2.5.3 has neither: the fallback after each token and
// the :root:not([data-hubitat-theme]) rules keep the light look there. Action links named dshGo*
// take the hub's primary button colours: dark green with white text in dark, brand green in light,
// with dark text there, since the hub's white on that green is 2.3:1.

private String pageCss() {
    String go = "#formApp button.hrefElem[name^='_action_href_dshGo']"
    return """<style>
#formApp .mdl-cell:has(> style:only-child){display:none}
#formApp .dsh-scroll{overflow-x:auto}
#formApp table.dsh-tbl{border-collapse:collapse;width:100%;font-size:14px}
#formApp .dsh-tbl th,#formApp .dsh-tbl td{border:1px solid var(--surface-border,#ddd);padding:6px 8px;text-align:left;vertical-align:top}
#formApp .dsh-tbl th{background:var(--surface-200,#eee);font-weight:600}
#formApp .dsh-tbl .dsh-c{text-align:center}
#formApp .dsh-pair{display:flex;gap:12px;align-items:stretch;margin:4px 0}
#formApp .dsh-dev{flex:1 1 0;min-width:0;border:1px solid var(--surface-border,#ddd);border-radius:6px;padding:10px 12px;overflow-wrap:anywhere}
#formApp .dsh-arrow{align-self:center;color:var(--text-color-secondary,#666);font-size:1.25rem}
#formApp .dsh-role{font-size:12px;letter-spacing:.04em;text-transform:uppercase;color:var(--text-color-secondary,#666)}
#formApp .dsh-chips{display:flex;flex-wrap:wrap;gap:4px;margin-top:8px}
#formApp .dsh-chip{font-size:12px;line-height:1.5;padding:0 8px;border-radius:10px;background:var(--surface-200,#eee);color:var(--text-color,#212121)}
#formApp .dsh-chip.dsh-warn{font-weight:600;background:var(--hubitat-warning-background,#ffecb3);color:var(--hubitat-warning-color,#8a5a00)}
#formApp .dsh-msg .p-message-wrapper{display:flex;gap:12px;align-items:flex-start;padding:12px 16px}
#formApp .dsh-msg .p-message-icon{font-size:1.25rem;line-height:1.4}
#formApp .dsh-msg .p-message-text{min-width:0;overflow-wrap:anywhere}
#formApp .dsh-msg ul{margin:6px 0 0;padding-left:20px}
#formApp .dsh-msg :is(.hub-text-success,.hub-text-warning,.hub-text-danger){color:inherit !important}
#formApp .dsh-note{font-size:13px;color:var(--text-color-secondary,#666)}
#formApp .mdl-cell:has(> button.hrefElem[name^='_action_href_dshCancel']){padding-left:8px;box-sizing:border-box}
${go}{background:var(--hubitat-brand-background,#81bc00) !important}
${go},${go} *{color:#1e1e1e !important}
:root[data-hubitat-theme=dark] ${go}{background:var(--hubitat-green-button-background,#006000) !important}
:root[data-hubitat-theme=dark] ${go},:root[data-hubitat-theme=dark] ${go} *{color:#fff !important}
:root:not([data-hubitat-theme]) #formApp .hub-text-success{color:#356700}
:root:not([data-hubitat-theme]) #formApp .hub-text-warning{color:#8a5a00}
:root:not([data-hubitat-theme]) #formApp .hub-text-danger{color:#d32f2f}
@media (max-width:37.5rem){#formApp .dsh-pair{flex-direction:column}#formApp .dsh-arrow{transform:rotate(90deg);align-self:flex-start;margin-left:12px}}
</style>"""
}

// Text in a hub status colour: success, warning or danger.
private String tone(String kind, Object text) {
    return "<span class='hub-text-${kind}'>${text}</span>"
}

private String muted(Object text) {
    return "<span class='text-color-secondary'>${text}</span>"
}

private String plural(int n, String noun) {
    return "${n} ${noun}${n == 1 ? '' : 's'}"
}

// A hub message box. tone: success, info, warn or error.
private String msgBox(String tone, String title, String body = null) {
    String icon = [success: "pi-check-circle", info: "pi-info-circle", warn: "pi-exclamation-triangle", error: "pi-times-circle"][tone]
    return "<div class='p-message p-component p-message-${tone} dsh-msg'><div class='p-message-wrapper'>" +
        "<span class='p-message-icon pi ${icon}' aria-hidden='true'></span><div class='p-message-text'>" +
        (title ? "<div class='font-semibold'>${title}</div>" : "") +
        (body ? "<div${title ? " class='mt-1'" : ''}>${body}</div>" : "") +
        "</div></div></div>"
}

// A table that follows the theme and scrolls sideways on a narrow screen. `centered` lists the
// column indexes to centre.
private String dshTable(List<String> headers, List<List<String>> rows, List<Integer> centered = []) {
    StringBuilder sb = new StringBuilder("<div class='dsh-scroll'><table class='dsh-tbl'><thead><tr>")
    headers.eachWithIndex { String h, int i -> sb << "<th${i in centered ? " class='dsh-c'" : ''}>${h}</th>" }
    sb << "</tr></thead><tbody>"
    rows.each { List<String> r ->
        sb << "<tr>"
        r.eachWithIndex { Object c, int i -> sb << "<td${i in centered ? " class='dsh-c'" : ''}>${c ?: ''}</td>" }
        sb << "</tr>"
    }
    return sb.append("</tbody></table></div>").toString()
}

// The two devices side by side: name, id, driver and capabilities; the capabilities the
// replacement lacks are flagged on it.
private String pairHtml(DeviceWrapper src, DeviceWrapper tgt) {
    if (src && tgt && src.id == tgt.id) {
        return msgBox("error", "Same device twice", "Pick a different replacement.")
    }
    List<String> srcCaps = src ? capabilityNames(src) : []
    List<String> tgtCaps = tgt ? capabilityNames(tgt) : []
    List<String> missing = (src && tgt) ? (srcCaps - tgtCaps).sort() : []
    Closure box = { String role, DeviceWrapper d, List<String> caps, List<String> lacks ->
        if (!d) return "<div class='dsh-dev'><div class='dsh-role'>${role}</div>${muted('Not selected')}</div>"
        String chips = caps.collect { "<span class='dsh-chip'>${it}</span>" }.join("") +
            lacks.collect { "<span class='dsh-chip dsh-warn'>no ${it}</span>" }.join("")
        return "<div class='dsh-dev'><div class='dsh-role'>${role}</div>" +
            "<div class='font-semibold'><a href='/device/edit/${d.id}' target='_blank'>${esc(d.displayName as String)}</a></div>" +
            "<div class='dsh-note'>ID ${d.id} · ${d.getTypeName()}</div>" +
            (chips ? "<div class='dsh-chips'>${chips}</div>" : "") + "</div>"
    }
    String verdict = ""
    if (src && tgt) {
        List<String> extra = (tgtCaps - srcCaps).sort()
        verdict = missing ? tone("warning", "${esc(tgt.displayName as String)} lacks ${missing.join(', ')}") :
            (extra ? muted("Capabilities match; ${esc(tgt.displayName as String)} also has ${extra.join(', ')}") : tone("success", "Capabilities match"))
        verdict = "<div class='mt-2'>${verdict}</div>"
    }
    return "<div class='dsh-pair'>" + box("Device to replace", src, srcCaps, []) +
        "<div class='dsh-arrow' aria-hidden='true'><i class='pi pi-arrow-right'></i></div>" +
        box("Replacement", tgt, tgtCaps - missing, missing) + "</div>" + verdict
}

private void hideDoneButton() {
    paragraph rawHtml: true, "<style>#formApp:has(.swap-confirm) #fieldsetAppButtons button[value='Done'] { display:none !important; }</style>"
}

private String issueConfirmToken(String action) {
    String token = UUID.randomUUID().toString()
    state.confirmToken = [action: action, token: token]
    return token
}

// "act" the first time a token is presented, "done" if the same page renders
// again for that click, "stale" otherwise.
private String consumeConfirmToken(String action, Map params) {
    String token = params?.token
    if (!token) return "stale"
    Map pending = state.confirmToken as Map
    if (pending?.action == action && pending.token == token) {
        state.remove("confirmToken")
        state.confirmUsed = token
        return "act"
    }
    return state.confirmUsed == token ? "done" : "stale"
}

// ---- Page Graph Discovery ----

// Walks an app's preference pages from mainPage, following every href with a 'page', until each
// of `wanted` has been seen. Returns a map keyed by page name with rendered input names and the
// parent-page breadcrumb chain (mainPage's is empty). Each page costs a full render, so the walk
// stops early and is capped at 8 pages.
private Map<String,Map> discoverPageGraph(int appId, Set<String> wanted) {
    Map<String,Map> graph = [:]
    List<List> queue = []
    queue << ["mainPage", [] as List<String>]
    Set<String> seen = [] as Set<String>
    Set<String> found = [] as Set<String>
    int hardCap = 8

    while (!queue.isEmpty() && graph.size() < hardCap && !found.containsAll(wanted)) {
        List head = queue.remove(0)
        String pageName = head[0] as String
        List<String> parents = head[1] as List<String>
        if (seen.contains(pageName)) continue
        seen << pageName

        Map pageData = null
        try {
            httpGet("${BASE_URL}/installedapp/configure/json/${appId}/${pageName}") { response ->
                if (response.status == 200) pageData = response.data as Map
            }
        } catch (Exception e) {
            logDebug "discoverPageGraph: cannot fetch ${pageName}: ${e.message}"
            continue
        }
        if (!pageData) continue

        Map cp = (pageData.configPage ?: [:]) as Map
        String actualName = (cp.name ?: pageName) as String
        Set<String> inputs = [] as Set<String>
        List<String> hrefPages = []
        ((cp.sections ?: []) as List).each { sec ->
            ((sec as Map).input ?: []).each { inp ->
                inputs << (((inp as Map).name) as String)
            }
            ((sec as Map).body ?: []).each { b ->
                Map elem = b as Map
                if (elem.element == "href" && elem.page) {
                    hrefPages << (elem.page as String)
                }
            }
        }
        graph[actualName] = [breadcrumbs: parents, inputs: inputs, hrefs: hrefPages]
        found.addAll(inputs.findAll { it in wanted })

        List<String> childParents = (parents + [actualName]) as List<String>
        hrefPages.each { String childPage ->
            if (!seen.contains(childPage)) {
                queue << [childPage, childParents]
            }
        }
    }
    return graph
}

// Resolves the home page for a settings input by scanning the page graph.
// Returns null if the input doesn't appear on any discoverable page (e.g. it
// only exists in stored settings but the page that renders it isn't reachable
// without further user input).
private Map locateInputPage(Map<String,Map> graph, String inputName) {
    String home = null
    List<String> breadcrumbs = []
    graph.each { String page, Map info ->
        if (home != null) return
        Set inputs = (info.inputs ?: ([] as Set)) as Set
        if (inputs.contains(inputName)) {
            home = page
            breadcrumbs = (info.breadcrumbs ?: []) as List<String>
        }
    }
    return [page: home, breadcrumbs: breadcrumbs]
}

// ---- Device Input Write ----
// A save to /installedapp/update/json keeps every setting it leaves out, so a swap posts the one
// device input it changes. Echoing the rest of the page corrupts some of them: configure/json
// returns an enum-multiple as a List whose toString() is not the form the save expects, and an
// unset input echoed as "[]" is stored as that string.

// Replaces sourceId with targetId in one main-page device input, then re-reads the app to check
// the input and that no other setting moved. Returns the result row; `before` and `after` hold
// the input's device ids, for undo.
private Map swapInput(Map entry, int sourceId, int targetId) {
    int appId = entry.appId as int
    String inputName = entry.inputName as String
    Map result = [appId: appId, appLabel: entry.appLabel, inputName: inputName, success: false, message: ""]
    try {
        Map cfg = fetchConfig(appId)
        Map input = cfg ? findMainInput(cfg, inputName) : null
        if (!input) {
            result.message = cfg ? "The input is no longer on the app's main page" : "Could not read the app's settings"
            return result
        }
        List<Integer> before = deviceIds((cfg.settings as Map)?.get(inputName))
        if (!before.contains(sourceId)) {
            result.message = "The source is no longer in this input"
            return result
        }
        if (hasInputCapability(targetId, (input.type ?: entry.inputType) as String) == false) {
            result.message = "Not swapped: ${capabilityRefusal((input.type ?: entry.inputType) as String)}"
            return result
        }
        List<Integer> after = before.collect { it == sourceId ? targetId : it }.unique()
        String err = writeDeviceInput(appId, cfg, input, after)
        if (err) {
            result.message = err
            return result
        }
        Map check
        try {
            check = checkWrite(appId, inputName, after, cfg.settings as Map)
        } catch (Exception e) {
            // The write has landed: report it as saved so the undo record keeps it, rather than as an error.
            logWarn "Could not verify ${entry.appLabel}/${inputName} after the save: ${e.message}"
            check = [notes: ["Saved; could not verify: ${e.message}"], problems: []]
        }
        if (check.problems) {
            // Put the input back. Settings the app changed on its own are reported, not rewritten:
            // re-sending them is what corrupts settings.
            String undoErr = writeDeviceInput(appId, cfg, input, before)
            Map back = undoErr ? null : checkWrite(appId, inputName, before, cfg.settings as Map)
            String outcome = undoErr ? "rolling back failed (${undoErr}); open the app and check it" :
                (deviceIdsOf(appId, inputName) as Set) == (before as Set) ? "rolled back to ${before.join(', ')}" :
                "rolling back did not land; open the app and check it"
            result.message = "Not swapped: ${(check.problems as List).join('; ')}; ${outcome}" +
                ((back?.problems as List) ? " (after rollback: ${(back.problems as List).join('; ')})" : "")
            logWarn "Swap rolled back for ${entry.appLabel}/${inputName}: ${result.message}"
            return result
        }
        result.before = before
        result.after = after
        result.success = true
        result.message = (check.notes as List).join("; ")
    } catch (Exception e) {
        result.message = "Error: ${e.message}"
        logError "Swap failed for ${entry.appLabel}/${inputName}: ${e.message}"
    }
    return result
}

private List<Integer> deviceIdsOf(int appId, String inputName) {
    return deviceIds((((fetchConfig(appId) ?: [:]).settings ?: [:]) as Map)[inputName])
}

private Map fetchConfig(int appId) {
    Map cfg = null
    httpGet([uri: BASE_URL, path: "/installedapp/configure/json/${appId}", timeout: 15]) { response ->
        if (response.status == 200) cfg = response.data as Map
    }
    return cfg
}

private Map findMainInput(Map cfg, String inputName) {
    Map cp = (cfg.configPage ?: [:]) as Map
    if ((cp.name ?: "mainPage") != "mainPage") return null
    for (sec in (cp.sections ?: [])) {
        for (inp in ((sec as Map).input ?: [])) {
            if ((inp as Map).name == inputName) return inp as Map
        }
    }
    return null
}

// A device setting as configure/json returns it: a Map of id -> label, a List, or a scalar id.
private List<Integer> deviceIds(Object value) {
    if (value instanceof Map) return (value as Map).keySet().collect { it.toString().toInteger() }
    if (value instanceof List) return (value as List).collect { it.toString().toInteger() }
    if (value == null || value.toString() in ["", "null"]) return []
    return value.toString().split(",").findAll { it.trim() }.collect { it.trim().toInteger() }
}

// Saves one device input with Done, so the app's updated() re-arms its subscriptions. Returns
// null on success, else the reason. An empty list is refused: the save can't clear a multi-select.
private String writeDeviceInput(int appId, Map cfg, Map input, List<Integer> ids) {
    if (!ids) return "Refusing to save an empty device list"
    String name = input.name as String
    List<List<String>> fields = [
        ["_action_update", "Done"],
        ["formAction", "update"],
        ["id", appId.toString()],
        ["version", (((cfg.app ?: [:]) as Map).version ?: "1").toString()],
        ["appTypeId", ""],
        ["appTypeName", ""],
        ["currentPage", "mainPage"],
        ["pageBreadcrumbs", "[]"],
        ["${name}.type".toString(), (input.type ?: "") as String],
        ["${name}.multiple".toString(), (input.multiple as boolean).toString()],
        ["settings[${name}]".toString(), ids.join(",")],
        ["deviceList", name],
        ["", ""],
        ["referrer", "${BASE_URL}/installedapp/list".toString()],
        ["url", "${BASE_URL}/installedapp/configure/${appId}/mainPage".toString()],
        ["_cancellable", "false"]
    ]
    String body = fields.collect { pair ->
        URLEncoder.encode(pair[0], "UTF-8") + "=" + URLEncoder.encode(pair[1], "UTF-8")
    }.join("&")
    logNet "POST body for app ${appId}: ${body}"

    String err = "No response"
    httpPost([
        uri: BASE_URL,
        path: "/installedapp/update/json",
        requestContentType: "application/x-www-form-urlencoded",
        body: body,
        textParser: true,
        timeout: 30
    ]) { response ->
        String respText = response.data?.text ?: ""
        err = (response.status == 200 && respText.contains('"success"')) ? null : "Save rejected: HTTP ${response.status} ${respText.take(200)}"
    }
    return err
}

// ---- Post-Write Verification ----

private String verifyWrite(int appId, String inputName, List<Integer> expected, Map settingsBefore) {
    Map check = checkWrite(appId, inputName, expected, settingsBefore)
    return ((check.notes as List) + (check.problems as List).collect { "Warning: ${it}" }).join("; ")
}

// Re-reads the app after a save. `problems` lists what makes the save unsafe to keep: the input
// did not land, another setting moved, or the app's page now fails to render.
private Map checkWrite(int appId, String inputName, List<Integer> expected, Map settingsBefore) {
    List<String> notes = [], problems = []
    Map cfg = fetchConfig(appId)
    if (!cfg) return [notes: ["Saved; could not re-read the app to verify"], problems: []]
    Map settingsAfter = (cfg.settings ?: [:]) as Map
    List<Integer> now = deviceIds(settingsAfter[inputName])
    if ((now as Set) == (expected as Set)) notes << "Verified: input now ${now.join(', ')}"
    else problems << "input is ${now.join(', ')}, expected ${expected.join(', ')}"

    Set<String> keys = ((settingsBefore ?: [:]).keySet() + settingsAfter.keySet()).collect { it.toString() } as Set<String>
    List<String> moved = keys.findAll { it != inputName && settingsBefore?.get(it) != settingsAfter[it] }.sort()
    if (moved) problems << "other settings changed: ${moved.join(', ')}"
    String pageError = ((cfg.configPage ?: [:]) as Map).error as String
    if (pageError) problems << "the app's page now shows an error: ${pageError.take(150)}"
    return [notes: notes, problems: problems]
}

// Once per app, after all its inputs are swapped. The subscriptions the app had on the source
// (names as the hub lists them, e.g. "switch.on") should now be on the target. Some apps name
// themselves after their devices at setup and keep that name, so a name still holding the old
// device's name is pointed out.
private void checkApps(List<Map> pending, List<Map> results, int targetId, String oldName) {
    results.findAll { it.success }.groupBy { it.appId }.each { appId, List<Map> rows ->
        Map last = rows[-1]
        String label = ((((fetchConfig(appId as int) ?: [:]).app ?: [:]) as Map).label ?: "") as String
        if (oldName && label.contains(oldName)) last.message = "${last.message}; The app's name still mentions ${oldName}; rename it if you like"
        List<String> expected = pending.findAll { (it.appId as int) == (appId as int) }
            .collectMany { (it.subscribedAttrs ?: []) as List }.collect { it as String }.unique()
        if (!expected) return
        Map status = null
        httpGet([uri: BASE_URL, path: "/installedapp/statusJson/${appId}", timeout: 15]) { response ->
            if (response.status == 200) status = response.data as Map
        }
        Set<String> onTarget = ((status?.eventSubscriptions ?: []) as List).findAll { sub ->
            Map s = sub as Map
            s.type == "DEVICE" && (s.typeId as int) == targetId
        }.collect { (it as Map).name as String } as Set<String>
        List<String> missing = (expected - onTarget).sort()
        last.message = "${last.message}; " + (missing ? "Warning: not subscribed to ${missing.join(', ')} on the target" : "Subscriptions confirmed")
    }
}

// ---- Undo ----

void appButtonHandler(String evt) {
    checkVersion()
    if (evt == "showPerInput") {
        state.showPerInput = true
    } else if (evt == "refreshScan") {
        state.remove("swapSelections")
        state.remove("scanCache")
    } else if (evt.startsWith("btnSwapSel:")) {
        String idx = evt.substring("btnSwapSel:".length())
        Map selections = state.swapSelections ?: [:]
        selections[idx] = (selections[idx] == "off") ? "on" : "off"
        state.swapSelections = selections
    }
}

// A selection is keyed by app and input, so a rescan that reorders the rows keeps each choice.
private String selKey(Map entry) {
    return "${entry.appId}:${entry.inputName}"
}

private String buttonLink(String btnName, String linkText, String color = "var(--hubitat-link-color, #1a77c9)", String font = "15px") {
    return "<div class='form-group'><input type='hidden' name='${btnName}.type' value='button'></div>" +
        "<div><div class='submitOnChange' onclick='buttonClick(this)' style='color:${color};cursor:pointer;font-size:${font}'>${linkText}</div></div>" +
        "<input type='hidden' name='settings[${btnName}]' value=''>"
}

// Puts each swapped input back to the exact device list it held before the swap. An input that
// changed since the swap is left alone and reported.
private void performUndo() {
    Map lastSwap = state.lastSwap as Map
    if (!lastSwap) {
        logWarn "No swap to undo"
        return
    }
    List<Map> swapResults = (lastSwap.results ?: []) as List<Map>
    logCmd "Undoing swap: ${lastSwap.targetId} → ${lastSwap.sourceId} across ${swapResults.size()} input(s)"

    List<Map> undone = swapResults.collect { Map entry ->
        int appId = entry.appId as int
        String inputName = entry.inputName as String
        Map row = [appId: appId, appLabel: entry.appLabel, inputName: inputName, success: false]
        try {
            if (entry.before == null) {
                row.message = "Swapped by an older version of this app; change it by hand"
                return row
            }
            List<Integer> before = (entry.before as List).collect { it as int }
            List<Integer> after = (entry.after as List).collect { it as int }
            Map cfg = fetchConfig(appId)
            Map input = cfg ? findMainInput(cfg, inputName) : null
            if (!input) {
                row.message = cfg ? "The input is no longer on the app's main page" : "Could not read the app's settings"
                return row
            }
            List<Integer> now = deviceIds((cfg.settings as Map)?.get(inputName))
            if ((now as Set) != (after as Set)) {
                row.message = "Changed since the swap (now ${now.join(', ')}); left alone"
                return row
            }
            String err = writeDeviceInput(appId, cfg, input, before)
            if (err) {
                row.message = err
                return row
            }
            row.before = now
            row.after = before
            row.success = true
            row.message = verifyWrite(appId, inputName, before, cfg.settings as Map)
        } catch (Exception e) {
            row.message = "Error: ${e.message}"
        }
        if (row.success) logInfo "Undo ${row.appLabel}/${inputName}: ${row.message}"
        else logError "Undo ${row.appLabel}/${inputName}: ${row.message}"
        return row
    }

    String devices = "${lastSwap.targetLabel} (${lastSwap.targetId}) -> ${lastSwap.sourceLabel} (${lastSwap.sourceId})"
    String auditError = appendAudit(undone.collect { Map r -> auditLine("undo", devices, r) })
    if (auditError) undone << [appLabel: "Audit log", inputName: AUDIT_FILE, success: false, message: "Not written: ${auditError}"]
    state.lastUndo = undone
    state.remove("lastSwap")
    state.remove("scanCache")
}

// ---- The hub's device swap ----
// The hub's swap exchanges the two device records (name, network id, driver, room, current
// states), so every app keeps its device id and reaches the new hardware. Two ways to drive it:
//
// - Swap Device (firmware with /hub2/swapDevice): a review returns a token, and a POST carrying
//   that token swaps. The hub refuses the POST if the devices or their apps changed since the
//   review, so the token is taken when the preview is built and spent on the confirm click.
// - Swap Apps Device (older firmware, or forceLegacySwap): this app opens a pending instance of
//   the built-in app, selects both devices on it and frames the hub's page; the user clicks the
//   hub's own swap button. The hub swaps when its page renders after that click, and every later
//   render swaps back. So an instance is framed once, and after that it is only deleted, never fetched.

// True when this firmware has the Swap Device API. A 200 or a 404 is remembered until the
// firmware changes; any other failure is retried on the next call.
private boolean swapApiAvailable() {
    String fw = location.hub.firmwareVersionString
    Map c = state.swapApi as Map
    if (c?.fw == fw) return c.ok as boolean
    Map r = swapApiCall("GET", "/hub2/swapDevice/devices")
    if (r.status == 200 && r.data instanceof List) {
        state.swapApi = [fw: fw, ok: true]
        return true
    }
    if (r.status == 404) state.swapApi = [fw: fw, ok: false]
    else logDebug "Swap Device API check: ${r.status ?: r.error}"
    return false
}

private boolean useSwapApi() {
    return !forceLegacySwap && swapApiAvailable()
}

// The hub's name for its swap: of the stored swap when given, else of the one this app would use.
private String hubSwapName(Map n = null) {
    boolean api = n?.api ? n.api == "hub2" : useSwapApi()
    return api ? "Swap Device" : "Swap Apps Device"
}

// One /hub2/swapDevice call: [status, data], data holding the hub's JSON (its `message` on a
// refusal). A connection failure leaves status 0 and sets `error`.
private Map swapApiCall(String method, String path, String token = null) {
    Map r = [status: 0]
    Map p = [uri: BASE_URL, path: path, timeout: 30]
    Closure handler = { resp -> r.status = resp.status; r.data = resp.data }
    try {
        if (method == "POST") {
            p.headers = ["X-Hubitat-Swap-Review": token ?: ""]
            p.body = ""
            p.requestContentType = "text/plain"
            httpPost(p, handler)
        } else {
            httpGet(p, handler)
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        r.status = e.statusCode
        try { r.data = e.response?.data } catch (Exception ignored) { }
    } catch (Exception e) {
        r.error = e.message ?: e.toString()
    }
    return r
}

private String swapApiMessage(Map r) {
    String m = (r.data instanceof Map ? (r.data as Map).message : null) as String
    return m ?: (r.error ?: "HTTP ${r.status}")
}

private boolean nativeReady(Map n) {
    return (n?.aid || n?.token) as boolean
}

// Shown in the preview when the hub accepts both devices.
// Returns true when the hub's swap is offered.
private boolean nativeSwapSection(int sourceId, int targetId, Set<String> subscribedAttrs) {
    Map n = nativePrepare("swap", sourceId, targetId)
    String name = hubSwapName(n)
    if (!nativeReady(n)) {
        section(name) {
            paragraph rawHtml: true, msgBox("info", "${name} isn't available for this pair",
                "The hub's ${name} can't do this swap: ${esc(n.reason as String)}. The per-input swap below can still change the inputs that accept ${esc(targetDevice.displayName as String)}.")
        }
        return false
    }
    List<Map> onTarget = (appsUsing(targetId as Long, referenceSource()) ?: []).findAll { Map a ->
        !a.dashboard && (a.id as int) != (app.id as int)
    }
    List<String> targetAttrs = targetDevice.getSupportedAttributes().collect { it.name as String }
    // A subscription can carry a value filter ("switch.on"); the attribute is the part before it.
    List<String> missing = ((subscribedAttrs ?: []).collect { (it as String).tokenize(".")[0] }.unique() - targetAttrs).sort()
    n.onTarget = onTarget.collect { Map a -> [id: a.id, label: a.label] }
    n.missingAttrs = missing
    state.native = n

    section("Swap everywhere with ${name}") {
        List<String> cautions = []
        if (onTarget) {
            cautions << "Apps that use ${esc(targetDevice.displayName as String)} now will move to the old hardware: " +
                onTarget.collect { Map a -> "<a href='/installedapp/configure/${a.id}' target='_blank'>${esc(a.label as String)}</a>" }.join(", ")
        }
        if (missing) {
            cautions << "Apps subscribe to ${missing.join(', ')}, which ${esc(targetDevice.displayName as String)} doesn't report."
        }
        String lead = "${name} swaps ${esc(sourceDevice.displayName as String)} in every app that uses it, however the app references it."
        paragraph rawHtml: true, cautions
            ? msgBox("warn", "Ready to swap everywhere, with cautions", lead + "<ul>" + cautions.collect { "<li>${it}</li>" }.join("") + "</ul>")
            : msgBox("success", "Ready to swap everywhere", lead)
        paragraph rawHtml: true, "<ul class='m-0'>" + [
            "Every app keeps using device ${sourceId}, which takes over the new hardware. No app setting changes.",
            "The name, label, room and driver move with the hardware: device ${sourceId} takes ${esc(targetDevice.displayName as String)}'s, and the old hardware becomes device ${targetId}.",
            "Event history stays with the device id."
        ].collect { "<li>${it}</li>" }.join("") + "</ul>"
        href name: "dshGoHubSwap", page: "nativeSwapPage", title: "Swap with ${name}…",
            description: n.api == "hub2" ? "Asks for confirmation, then swaps" : "Opens the hub's swap page with both devices selected"
    }
    return true
}

// Returns the stored swap for this pair, or prepares a new one: a review token from Swap Device,
// or a pending Swap Apps Device instance with both devices selected. Without a token or an
// `aid`, `reason` says why the hub won't do it.
private Map nativePrepare(String mode, int oldId, int newId) {
    Map n = state.native as Map
    if (n?.framed && !n.result) {
        // a swap shown but never checked is settled and logged first
        if (nativeFinalize()?.pending) return n + [reason: "the last swap is not checked yet; open Check the result"]
        n = state.native as Map
    }
    boolean api = useSwapApi()
    if (nativeReady(n) && !n.framed && n.api == (api ? "hub2" : "app") && n.mode == mode &&
        (n.oldId as int) == oldId && (n.newId as int) == newId) return n
    nativeDiscard()
    if (api) {
        n = apiPrepare([api: "hub2", mode: mode, oldId: oldId, newId: newId])
        state.native = n
        return n
    }
    n = [api: "app", mode: mode, oldId: oldId, newId: newId]
    try {
        Integer aid = openSwapInstance()
        if (aid == null) {
            n.reason = "the hub did not open its swap page"
        } else {
            n.aid = aid
            state.native = n   // stored first, so nativeDiscard() can delete it if a step below fails
            String why = swapSelect(aid, "oldDev", oldId)
            if (why == NOT_OFFERED) why = refusalReason(oldId, null)
            if (!why) {
                why = swapSelect(aid, "newDev", newId)
                if (why == NOT_OFFERED) why = refusalReason(newId, oldId)
            }
            if (!why && !swapButtonShown(aid)) why = "the hub did not show its swap button"
            if (why) {
                nativeDiscard()
                n = [api: "app", mode: mode, oldId: oldId, newId: newId, reason: why]
            }
        }
    } catch (Exception e) {
        logWarn "Swap Apps Device: ${e}"
        nativeDiscard()
        n = [api: "app", mode: mode, oldId: oldId, newId: newId, reason: e.message ?: e.toString()]
    }
    state.native = n
    return n
}

// Asks Swap Device to review the pair. The review changes nothing; its token is kept for the swap.
private Map apiPrepare(Map n) {
    Map r = swapApiCall("GET", "/hub2/swapDevice/${n.oldId}/${n.newId}")
    Map d = (r.data instanceof Map ? r.data : [:]) as Map
    if (r.status == 200 && d.token) {
        n.token = d.token as String
    } else {
        n.reason = apiRefusal(n.oldId as int, n.newId as int, r)
    }
    return n
}

// The hub answers one message for any device it won't swap, so the device it left out of its
// list is found and explained here.
private String apiRefusal(int oldId, int newId, Map r) {
    String msg = swapApiMessage(r)
    if (r.status == 409 && msg.contains("eligible")) {
        Map list = swapApiCall("GET", "/hub2/swapDevice/devices")
        if (list.data instanceof List) {
            List<Integer> ids = (list.data as List).collect { (it as Map).id as Integer }
            if (!ids.contains(oldId)) return refusalReason(oldId, null)
            if (!ids.contains(newId)) return refusalReason(newId, null)
        }
    }
    if (r.status == 409 && msg.contains("share")) {
        return "${(targetDevice?.id as Integer) == newId ? targetDevice.displayName : "device ${newId}"} shares no function with " +
            "${(sourceDevice?.id as Integer) == oldId ? sourceDevice.displayName : "device ${oldId}"} that the hub can swap"
    }
    return msg.replaceAll(/\.$/, "")
}

// The Settings link /installedapp/direct/swapDevice redirects to create, then to the new instance.
private Integer openSwapInstance() {
    String path = "/installedapp/direct/swapDevice"
    for (int hop = 1; hop <= 2; hop++) {
        String loc = null
        httpGet([uri: BASE_URL, path: path, followRedirects: false, textParser: true, timeout: 15]) { resp ->
            loc = resp.headers?."Location"?.toString() ?: resp.getFirstHeader("Location")?.value
        }
        java.util.regex.Matcher m = (loc =~ /\/installedapp\/configure\/(\d+)/)
        if (m.find()) return m.group(1) as Integer
        java.util.regex.Matcher c = (loc =~ /\/installedapp\/create\/(\d+)/)
        if (hop == 1 && c.find()) {
            path = "/installedapp/create/${c.group(1)}"
        } else {
            logWarn "Swap Apps Device: unexpected redirect ${loc}"
            return null
        }
    }
    return null
}

// Selects a device on the pending instance after checking the hub offers it. Reading the page is
// safe here: the instance has not been framed, so its swap button has not been clicked.
private String swapSelect(int aid, String inputName, int deviceId) {
    Map cfg = fetchConfig(aid)
    Map input = cfg ? findMainInput(cfg, inputName) : null
    if (!input) return "the hub's swap page has no ${inputName} selector"
    List ids = []
    def opts = input.options
    if (opts instanceof Map) ids = (opts as Map).keySet().collect { it.toString() }
    else ((opts ?: []) as List).each { o -> if (o instanceof Map) ids.addAll((o as Map).keySet().collect { it.toString() }) }
    if (!ids.contains(deviceId.toString())) return NOT_OFFERED
    String body = [
        ["formAction", "update"], ["id", aid.toString()],
        ["version", (((cfg.app ?: [:]) as Map).version ?: "1").toString()],
        ["currentPage", "mainPage"], ["pageBreadcrumbs", "[]"],
        ["${inputName}.type".toString(), "enum"], ["${inputName}.multiple".toString(), "false"],
        ["settings[${inputName}]".toString(), deviceId.toString()],
        ["referrer", "${BASE_URL}/installedapp/list".toString()],
        ["url", "${BASE_URL}/installedapp/configure/${aid}/mainPage".toString()], ["_cancellable", "false"]
    ].collect { p -> URLEncoder.encode(p[0], "UTF-8") + "=" + URLEncoder.encode(p[1], "UTF-8") }.join("&")
    String err = "no response"
    httpPost([uri: BASE_URL, path: "/installedapp/update/json", requestContentType: "application/x-www-form-urlencoded",
              body: body, textParser: true, timeout: 30]) { resp ->
        err = resp.status == 200 ? null : "HTTP ${resp.status}"
    }
    return err ? "the hub did not take the ${inputName} selection (${err})" : null
}

private boolean swapButtonShown(int aid) {
    Map cp = ((fetchConfig(aid) ?: [:]).configPage ?: [:]) as Map
    return ((cp.sections ?: []) as List).any { sec ->
        ((sec as Map).input ?: []).any { inp -> (inp as Map).type == "button" && (inp as Map).name != "closeApp" }
    }
}

@Field static final String NOT_OFFERED = "not offered"

// Why the hub left a device out of its swap page's choices, from the device's own record. `oldId`
// is set when the device is the replacement, so missing capabilities can be named.
private String refusalReason(int deviceId, Integer oldId) {
    Map fj = fetchDeviceJson(deviceId)
    Map d = ((fj?.device ?: [:]) as Map)
    String name = (d.label ?: d.name ?: "Device ${deviceId}") as String
    if (d.parentAppId) {
        String parent = ((fj.parentApp ?: [:]) as Map).label ?: "app ${d.parentAppId}"
        return "${name} is a child device of ${parent}, and the hub only swaps child devices of a few built-in integrations"
    }
    if (d.parentDeviceId) {
        Map p = ((fetchDeviceJson(d.parentDeviceId as int)?.device ?: [:]) as Map)
        return "${name} is a component of ${p.label ?: p.name ?: "device ${d.parentDeviceId}"}, and the hub doesn't swap component devices"
    }
    if (oldId != null) {
        // The hub offers a replacement that shares at least one capability with the old device, these aside.
        List<String> ignored = ["Actuator", "Sensor", "Refresh", "Configuration", "Initialize", "Polling", "Battery"]
        Map old = ((fetchDeviceJson(oldId)?.device ?: [:]) as Map)
        List<String> shared = (((old.capabilities ?: []) as List).collect { it as String }
            .intersect(((d.capabilities ?: []) as List).collect { it as String }) - ignored)
        if (!shared) {
            String oldName = (old.label ?: old.name ?: "device ${oldId}") as String
            return "${name} shares no capability with ${oldName} (${ignored.join(', ')} don't count), so the hub doesn't offer it as the replacement"
        }
    }
    return "the hub doesn't offer ${name} ${oldId != null ? 'as the replacement' : 'for swapping'}"
}

private Map fetchDeviceJson(int deviceId) {
    Map out = null
    try {
        httpGet([uri: BASE_URL, path: "/device/fullJson/${deviceId}", timeout: 15]) { resp -> out = resp.data as Map }
    } catch (Exception e) {
        logDebug "fullJson ${deviceId}: ${e.message}"
    }
    return out
}

// Drops the stored review token, or deletes the stored pending instance without rendering it.
private void nativeDiscard() {
    Map n = state.native as Map
    if (n?.token) {
        n.remove("token")
        state.native = n
    }
    if (!n?.aid) return
    try {
        httpGet([uri: BASE_URL, path: "/installedapp/delete/${n.aid}", followRedirects: false, textParser: true, timeout: 15]) { }
    } catch (Exception e) {
        logDebug "Swap Apps Device: delete of instance ${n.aid}: ${e.message}"
    }
    n.remove("aid")
    state.native = n
}

// The hub passes the last link's params to every page that follows, so the page name, never a
// param, says whether this is a swap or an undo.
Map nativeSwapPage(Map params = null) {
    return nativeFramePage("nativeSwapPage")
}

Map nativeUndoPage(Map params = null) {
    Map n = state.native as Map
    Map lastSwap = state.lastSwap as Map
    if (!(n?.mode == "undo" && n.framed) && lastSwap?.method == "native") {
        nativePrepare("undo", lastSwap.sourceId as int, lastSwap.targetId as int)
    }
    return nativeFramePage("nativeUndoPage")
}

private Map nativeFramePage(String pageName) {
    Map n = state.native as Map
    boolean undo = n?.mode == "undo"
    String name = hubSwapName(n)
    dynamicPage(name: pageName, title: undo ? "Undo with ${name}" : "Swap with ${name}", install: false, uninstall: false) {
        if (n?.framed) {
            section {
                paragraph rawHtml: true, pageCss() + msgBox("info", n.api == "hub2" ? "This swap was already sent to the hub."
                    : "The hub's swap page was already shown", n.api == "hub2" ? null : "Showing it again could reverse the swap.")
                href "nativeCheckPage", title: "Check the result", description: ""
            }
            return
        }
        if (!nativeReady(n)) {
            section {
                paragraph rawHtml: true, pageCss() + (n?.reason ? msgBox("error", "${name} can't do this", "${esc(n.reason as String)}.") : "Nothing to swap.")
                href "mainPage", title: "Back to the devices", description: ""
            }
            return
        }
        if (n.api == "hub2") {
            apiConfirmSections(n, undo)
            return
        }
        n.before = deviceRecords([n.oldId as int, n.newId as int])
        if (!n.before[n.oldId.toString()] || !n.before[n.newId.toString()]) {
            // Without both records the swap could never be checked: stop before it is shown.
            section {
                paragraph rawHtml: true, pageCss() + msgBox("error", "The devices could not be read", "Go back and try again.")
                href "mainPage", title: "Back to the devices", description: ""
            }
            return
        }
        n.framed = true
        state.native = n
        section(sectionClass: "swap-confirm") {
            hideDoneButton()
            paragraph rawHtml: true, pageCss() + (undo
                ? "Both devices are selected so the hub swaps them back. Click the hub's swap button below to undo the swap."
                : "Both devices are selected. Click the hub's swap button below to swap them in every app.")
            paragraph rawHtml: true, nativeFrameHtml(n.aid as int)
            href "nativeCheckPage", title: "Check the result", description: "Also opens on its own after the swap, Done or Cancel"
        }
    }
}

// The Swap Device confirmation. Its link carries a single-use token to the check page, which
// sends the swap only the first time it sees that token.
private void apiConfirmSections(Map n, boolean undo) {
    String oldLabel = esc(deviceLabel(n.oldId as int))
    String newLabel = esc(deviceLabel(n.newId as int))
    section(sectionClass: "swap-confirm") {
        hideDoneButton()
        paragraph rawHtml: true, pageCss() + (undo ? "" : backupBox())
        paragraph rawHtml: true, (undo
            ? "The hub will swap ${oldLabel} (ID ${n.oldId}) and ${newLabel} (ID ${n.newId}) back, so the apps use the original hardware again."
            : "The hub will swap ${oldLabel} (ID ${n.oldId}) and ${newLabel} (ID ${n.newId}): every app that uses device ${n.oldId} reaches the hardware that is ${newLabel} now.") +
            "<div class='dsh-note mt-2'>If the devices or their apps changed since the preview, the hub refuses the swap and changes nothing.</div>"
        href name: "dshGoHubConfirm", page: "nativeCheckPage", title: undo ? "Swap them back" : "Swap devices", description: "", width: 4,
            params: [token: issueConfirmToken("native")]
        href name: "dshCancelHub", page: undo ? "mainPage" : "previewPage", title: "Cancel", description: "", width: 4
    }
}

private String deviceLabel(int deviceId) {
    Map d = (fetchDeviceJson(deviceId)?.device ?: [:]) as Map
    return (d.label ?: d.name ?: "device ${deviceId}") as String
}

// Spends the review token: records both devices, marks the swap as sent, then posts it. A refusal
// is kept for nativeFinalize() to report.
private void apiSwap() {
    Map n = state.native as Map
    if (n?.api != "hub2" || !n.token || n.framed) return
    n.before = deviceRecords([n.oldId as int, n.newId as int])
    if (!n.before[n.oldId.toString()] || !n.before[n.newId.toString()]) {
        // Without both records the swap could never be checked: it is not sent.
        n.remove("token")
        n.framed = true
        n.result = [outcome: "unchanged", cleanup: [], message: "Nothing changed: the devices could not be read before the swap. Try again."]
        state.native = n
        return
    }
    n.framed = true
    String token = n.remove("token") as String
    state.native = n
    Map r = swapApiCall("POST", "/hub2/swapDevice/${n.oldId}/${n.newId}", token)
    if (r.status != 200) {
        n.refused = swapApiMessage(r)
        logWarn "Swap Device refused the swap: ${n.refused}"
    }
    state.native = n
}

// Frames the hub's page without its menu and header. Once the hub shows its result, the script
// deletes the instance (a reload would swap back) and opens the check page. It waits for the
// page's Cancel/Done button before deciding, because the hub draws the page after the frame loads.
private String nativeFrameHtml(int aid) {
    String checkUrl = "/installedapp/configure/${app.id}/nativeCheckPage"
    return """
<iframe id="swapFrame" src="/installedapp/configure/${aid}/mainPage" style="width:100%;height:360px;border:1px solid var(--surface-border)"></iframe>
<script>
(function () {
    let finished = false
    const leave = () => { if (!finished) { finished = true; window.location.href = '${checkUrl}' } }
    const timer = setInterval(() => {
        let d
        try { d = document.getElementById('swapFrame').contentDocument } catch (e) { return }
        if (!d || !d.location || d.location.href === 'about:blank') return
        if (d.location.pathname.indexOf('/installedapp/configure/${aid}') !== 0) { clearInterval(timer); leave(); return }
        d.querySelectorAll('#divSideMenu, #divMainUIMenu, #divMainUIHeader, #divMainUIFooter').forEach(e => e.remove())
        if (!d.getElementById('settings[closeApp]') || d.getElementById('settings[oldDev]')) return
        clearInterval(timer)
        fetch('/installedapp/delete/${aid}', {cache: 'no-store'}).finally(() => setTimeout(leave, 2500))
    }, 500)
})()
</script>"""
}

// A Swap Device confirmation link brings its token here; the hub can also pass along the params
// of the link that opened the framed swap page, and those carry no token for this action.
Map nativeCheckPage(Map params = null) {
    if (consumeConfirmToken("native", params) == "act") apiSwap()
    Map result = nativeFinalize()
    String name = hubSwapName(state.native as Map)
    dynamicPage(name: "nativeCheckPage", title: "${name} result", install: false, uninstall: false, nextPage: "mainPage") {
        if (!result) {
            section {
                paragraph rawHtml: true, pageCss() + "No ${name} swap to check."
                href "mainPage", title: "Back to the devices", description: ""
            }
            return
        }
        section {
            List look = [swapped: ["success", "Done"], unchanged: ["info", "Nothing changed"]][result.outcome] ?: ["error", "Check the devices"]
            paragraph rawHtml: true, pageCss() + msgBox(look[0] as String, look[1] as String, result.message as String)
            List cleanup = (result.cleanup ?: []) as List
            if (cleanup) paragraph rawHtml: true, "<div class='font-semibold'>Next steps</div><ul class='mt-1'>" + cleanup.collect { "<li>${it}</li>" }.join("") + "</ul>"
            paragraph rawHtml: true, auditNote()
            href "mainPage", title: "Back to the devices", description: ""
        }
    }
}

// Settles a framed swap once: deletes the instance unrendered, compares the two device records
// with the ones read before framing, logs the outcome and records the swap for undo.
private Map nativeFinalize() {
    Map n = state.native as Map
    if (!n?.framed) return null
    if (n.result) return n.result as Map
    nativeDiscard()
    n = state.native as Map
    String oldKey = n.oldId.toString()
    String newKey = n.newId.toString()
    Map before = (n.before ?: [:]) as Map
    Map after = deviceRecords([n.oldId as int, n.newId as int])
    if (!before[oldKey] || !before[newKey] || !after[oldKey] || !after[newKey]) {
        // A device read failed: report it without settling, so the next check reads again.
        return [outcome: "unclear", cleanup: [], pending: true,
                message: "The devices could not be read to check the swap; check devices ${oldKey} and ${newKey}."]
    }
    Map bOld = (before[oldKey] ?: [:]) as Map, bNew = (before[newKey] ?: [:]) as Map
    Map aOld = (after[oldKey] ?: [:]) as Map, aNew = (after[newKey] ?: [:]) as Map
    boolean undo = n.mode == "undo"
    String name = hubSwapName(n)
    String outcome = (aOld.dni == bNew.dni && aNew.dni == bOld.dni) ? "swapped" :
        ((aOld.dni == bOld.dni && aNew.dni == bNew.dni) ? "unchanged" : "unclear")

    Map result = [outcome: outcome, cleanup: []]
    String pair = "${bOld.label} (${oldKey}) <-> ${bNew.label} (${newKey})"
    if (outcome == "swapped") {
        state.remove("scanCache")
        result.message = undo ? "Swapped back: the apps use the original hardware again." :
            "Swapped: every app that used device ${oldKey} now reaches the hardware that was ${esc(bNew.label as String)}."
        if (undo) {
            state.remove("lastSwap")
            state.lastUndo = [[appLabel: name, inputName: "all apps", success: true, message: "swapped back"]]
        } else {
            state.lastSwap = [method: "native", api: n.api ?: "app", sourceId: n.oldId, targetId: n.newId,
                              sourceLabel: bOld.label, targetLabel: bNew.label]
            state.remove("lastUndo")
            app.removeSetting("sourceDevice")
            app.removeSetting("targetDevice")
            result.cleanup = nativeCleanup(n, bOld, aOld, aNew)
        }
    } else if (outcome == "unchanged") {
        result.message = n.refused ? "Nothing changed: the hub refused the swap (${n.refused}). Go back to the preview to review it again." :
            "Nothing changed: the swap was not done."
    } else {
        result.message = "The devices changed in an unexpected way; check devices ${oldKey} and ${newKey}."
    }
    String detail = outcome == "swapped" ? "ok: network ids exchanged" : "not done: ${outcome}${n.refused ? " (${n.refused})" : ''}"
    String line = "${new Date().format('yyyy-MM-dd HH:mm:ss z', location.timeZone)} | ${name} ${undo ? 'undo' : 'swap'} | ${pair} | all apps | ${detail}"
    state.auditError = appendAudit([line])
    logCmd "${name} ${undo ? 'undo' : 'swap'} ${pair}: ${outcome}"

    n.result = result
    state.native = n
    return result
}

private String esc(String s) {
    if (s == null) return ""
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;").replace('"', "&quot;")
}

private List<String> nativeCleanup(Map n, Map bOld, Map aOld, Map aNew) {
    List<String> lines = []
    lines << "Device ${n.oldId}, the one your apps use, is now named <b>${esc(aOld.label as String)}</b>. " +
        "<a href='/device/edit/${n.oldId}' target='_blank'>Open it</a> to rename it" +
        (bOld.room && bOld.room != aOld.room ? " or put it back in room <b>${esc(bOld.room as String)}</b>" : "") + "."
    lines << "The old hardware is now device ${n.newId}, <b>${esc(aNew.label as String)}</b>. " +
        "<a href='/device/edit/${n.newId}' target='_blank'>Open it</a> to remove it or reuse it."
    List onTarget = (n.onTarget ?: []) as List
    if (onTarget) {
        lines << tone("warning", "These apps used the replacement before the swap and now use the old hardware: " +
            onTarget.collect { a -> "<a href='/installedapp/configure/${(a as Map).id}' target='_blank'>${esc((a as Map).label as String)}</a>" }.join(", "))
    }
    List missing = (n.missingAttrs ?: []) as List
    if (missing) {
        lines << tone("warning", "Apps subscribe to ${missing.join(', ')}, which the new hardware doesn't report.")
    }
    return lines
}

// [id: [dni, label, room]] for the given device ids, read from /device/fullJson.
private Map deviceRecords(List<Integer> ids) {
    Map out = [:]
    ids.each { Integer id ->
        try {
            httpGet([uri: BASE_URL, path: "/device/fullJson/${id}", timeout: 15]) { resp ->
                Map d = ((resp.data as Map)?.device ?: [:]) as Map
                out[id.toString()] = [dni: d.deviceNetworkId, label: (d.label ?: d.name) as String, room: d.roomName]
            }
        } catch (Exception e) {
            // A failed read leaves the id out; callers treat a missing record as unknown.
            logWarn "Device ${id} read failed: ${e.message}"
        }
    }
    return out
}

// ---- Audit Log ----
// One line per input a swap or undo touched, appended to AUDIT_FILE. File Manager has no append,
// so the file is read and written back whole.

private String auditLine(String action, String devices, Map r) {
    String ts = new Date().format("yyyy-MM-dd HH:mm:ss z", location.timeZone)
    String ids = r.before != null ? " | [${(r.before as List).join(',')}] -> [${(r.after as List).join(',')}]" : ""
    String outcome = (r.success as boolean) ? "ok" : "not done"
    return "${ts} | ${action} | ${devices} | app ${r.appLabel} (${r.appId}) input ${r.inputName}${ids} | ${outcome}: ${r.message}"
}

// Returns null on success, else the reason. A missing file is started fresh; any other read
// failure skips the write, so a log that can't be read is never replaced by a partial one.
private String appendAudit(List<String> lines) {
    if (!lines) return null
    String existing = ""
    try {
        byte[] bytes = downloadHubFile(AUDIT_FILE)
        if (bytes) existing = new String(bytes, "UTF-8")
    } catch (Exception e) {
        if (!getObjectClassName(e).endsWith(".NoSuchFileException")) {   // getObjectClassName returns the FQN
            logWarn "Audit log not written: could not read ${AUDIT_FILE}: ${e}"
            return "could not read ${AUDIT_FILE} (${e.message})"
        }
    }
    try {
        uploadHubFile(AUDIT_FILE, (existing + lines.join("\n") + "\n").getBytes("UTF-8"))
    } catch (Exception e) {
        logWarn "Audit log not written: ${e}"
        return e.message ?: e.toString()
    }
    return null
}

// The hub's mobile dashboards list devices by room (plus "All Devices" and "Devices without
// room"), so they follow the target once it is in the source's room; nothing in them is swapped.
String dashboardAdvice(String sourceRoom, String targetRoom, String targetName, Long targetId) {
    if (sourceRoom && sourceRoom != targetRoom) {
        return "These dashboards list devices by room. Put <a href='/device/edit/${targetId}' target='_blank'>${esc(targetName)}</a> " +
            "in room <b>${esc(sourceRoom)}</b>" + (targetRoom ? " (it is in <b>${esc(targetRoom)}</b> now)" : "") +
            " so they show it. The source drops off them once it is removed."
    }
    return "Nothing to do: these dashboards list devices by room, and they will show ${esc(targetName)} on their own."
}

// ---- Apps using a device ----
// getAppsUsingDevice is fast but reaches apps this app was never granted, so the platform may
// restrict it. When it fails, appsUsing() falls back to /device/fullJson: slower, and without the
// mobile dashboards. A missing method or a sandbox block is remembered until the firmware changes;
// any other error falls back for this run only. Results are plain maps; nothing else here touches
// the platform's InstalledApp objects.
//
// Mobile dashboards (children of the hub's Easy Mobile Dashboard Parent) are flagged `dashboard`:
// they list devices by room and hold no input to swap. The flag comes from the parent's app type;
// if that ever misses, a dashboard shows up as an app to check by hand, the safe side.

private Map referenceSource() {
    String fw = location.hub.firmwareVersionString
    if (state.refSourceFw != fw) {
        state.remove("refSource")
        state.remove("refSourceFw")
    }
    if (forceLoopback) return [loopback: true, reason: "forced in settings"]
    if (state.refSource == "loopback") return [loopback: true, reason: "platform API unavailable on ${fw}"]
    return [loopback: false]
}

private void platformFailed(Map src, Exception e) {
    src.loopback = true
    src.reason = e.toString()
    if (e instanceof MissingMethodException || e instanceof SecurityException) {
        state.refSource = "loopback"
        state.refSourceFw = location.hub.firmwareVersionString
    }
    logWarn "platform API failed (${e}); using the loopback endpoints"
}

// Some built-in apps (Notifier) can hold the label "null"; fall back to the app type and id.
private String appLabelOf(Object label, Object name, Object id) {
    String l = label as String
    return (l && l != "null") ? l : "${name} ${id}"
}

// Apps using the device as [id, label, type, disabled, dashboard] maps, or null when it can't be read.
private List<Map> appsUsing(Long deviceId, Map src) {
    if (!src.loopback) {
        try {
            return (getAppsUsingDevice(deviceId) ?: []).collect { a ->
                [id: a.id as Long, label: appLabelOf(a.label, a.name, a.id), type: (a.appType?.name ?: a.name) as String,
                 disabled: a.disabled == true, dashboard: isDashboardParent(a.parentAppId as Long, src)]
            }
        } catch (Exception e) {
            platformFailed(src, e)
        }
    }
    List<Map> out = null
    try {
        httpGet([uri: BASE_URL, path: "/device/fullJson/${deviceId}", timeout: 15]) { response ->
            if (response.status == 200) {
                out = ((response.data.appsUsing ?: []) as List).collect { Map a ->
                    [id: a.id as Long, label: appLabelOf(a.label, a.name, a.id), type: a.name as String,
                     disabled: a.disabled == true, dashboard: false]
                }
            }
        }
    } catch (Exception e) {
        logError "fullJson ${deviceId}: ${e.message}"
    }
    return out
}

private boolean isDashboardParent(Long parentAppId, Map src) {
    if (parentAppId == null) return false
    Map cache = (src.parentTypes ?: (src.parentTypes = [:])) as Map
    if (!cache.containsKey(parentAppId)) {
        def p = getAppByAppId(parentAppId)
        cache[parentAppId] = p?.appType?.namespace == "hubitat" && p?.appType?.name == DASHBOARD_PARENT_TYPE
    }
    return cache[parentAppId] as boolean
}

// ---- Lifecycle ----

void installed() {
    logDebug "installed()"
    initialize()
}

void updated() {
    logDebug "updated()"
    unsubscribe()
    initialize()
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
}

void uninstalled() {
    logDebug "uninstalled()"
    nativeDiscard()
}

void initialize() {
    logDebug "initialize()"
    checkVersion(false)
    // The app offers no rename, so its label follows the app's name.
    if (app.getLabel() != app.getName()) app.updateLabel(app.getName())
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
