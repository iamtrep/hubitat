// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 Platform Switcher

 Moves this hub to the latest public release, to the latest beta, or to any platform build
 stored on it, and downloads older version lines so they can be switched to. It does what the
 Diagnostic Tool's Download Latest Version and Restore Previous Version buttons do, without the
 MAC login, from one app page.

 Calls: the main platform (port 8080) where it has an equivalent, the Diagnostic Tool (port 8081)
 for the latest-public download and the switch, which the platform does not offer. Platform calls
 go to 127.0.0.1, so hub security does not apply. Diagnostic Tool calls go to the hub's own LAN
 address: with an access list in force (Settings, Network), port 8081 refuses 127.0.0.1 after a
 reboot but accepts a listed address.
 */

import groovy.transform.Field

@Field static final String CODE_VERSION = "0.1.1"

@Field static final String HUB_BASE = "http://127.0.0.1:8080"

// Every version line released by 2026-12, oldest first; 2.3.4 is the oldest downloadPlatform serves.
// A later line is learned from the builds the hub knows (running, stored, latest public), so a hub
// that only knows 2.6 builds still knows every 2.5 line.
@Field static final List<String> HISTORY_LINES = ["2.3.4", "2.3.5", "2.3.6", "2.3.7", "2.3.8", "2.3.9",
                                                 "2.4.0", "2.4.1", "2.4.2", "2.4.3", "2.4.4",
                                                 "2.5.0", "2.5.1", "2.5.2", "2.5.3"]

@Field static final long PUBLIC_DOWNLOAD_LIMIT_MS = 10 * 60 * 1000L
@Field static final long LINE_DOWNLOAD_LIMIT_MS = 10 * 60 * 1000L
@Field static final long UPDATE_START_LIMIT_MS = 30 * 1000L
@Field static final long UPDATE_LIMIT_MS = 30 * 60 * 1000L
@Field static final long SWITCH_RESULT_LIMIT_MS = 30 * 60 * 1000L
@Field static final int SWITCH_DELAY_S = 5
@Field static final long CONFIRM_LIMIT_MS = 10 * 60 * 1000L
@Field static final int SWITCH_WATCHDOG_S = 600
// The first build whose platform answers /hub/cloud/firmwareStorage, which lists the stored builds.
@Field static final String STORAGE_LIST_SINCE = "2.5.3.130"
@Field static final String ROLLBACK_REASON = "Retained rollback firmware"

definition(
    name: "Platform Switcher",
    namespace: "iamtrep",
    author: "pj",
    description: "Install the latest public release, the latest beta or any stored platform build on this hub",
    category: "Utility",
    menu: "Utilities",
    iconUrl: "",
    iconX2Url: "",
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/PlatformSwitcher/PlatformSwitcher.groovy",
    singleInstance: true,
    installOnOpen: true,
    singleThreaded: true
)

preferences {
    page(name: "mainPage")
}

// ── Lifecycle ─────────────────────────────────────────────────────────────────────────────

void installed() {
    initialize()
}

void updated() {
    unsubscribe()
    unschedule()
    initialize()
}

void initialize() {
    checkVersion(false)
    subscribe(location, "systemStart", "systemStartHandler")
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
    resumeOp()
}

/** unschedule() in updated() drops a running poll; arm it again. A queued switch is not re-armed. */
private void resumeOp() {
    Map op = state.op
    if (!op) return
    switch (op.step) {
        case "getLatest": runIn(1, "sendGetLatest", [data: [nonce: op.nonce]]); break
        case "pollSetup": runIn(5, "pollSetup"); break
        case "pollStorage": runIn(10, "pollStorage"); break
        case "pollUpdate": runIn(5, "pollUpdate"); break
        case "switchQueued":
        case "updateQueued":
            finishOp(false, "Cancelled: the app settings were saved before the request went out.")
            break
        default: break
    }
}

// ── Page ──────────────────────────────────────────────────────────────────────────────────

Map mainPage(Map params = null) {
    expireOp()
    String running = location.hub.firmwareVersionString
    Map setup = hubGetJson(diagBase(), "/setupStatus", 5)
    Map op = state.op
    // No setupStatus answer: a Diagnostic Tool download may be running, so use the saved list.
    boolean downloadMayRun = op != null || setup == null || setup.inProgress == true
    Map storage = readStorage(downloadMayRun)
    // No cloud check while an action runs: the page refreshes every 3 s then.
    Map offer = op ? null : hubGetJson(HUB_BASE, "/hub/cloud/checkForUpdate", 10)
    Map confirm = expireConfirm()
    boolean hubBusy = (storage?.busy == true) || (setup?.inProgress == true)
    boolean busy = op != null || hubBusy
    boolean lowSpace = storage?.lowSpace == true
    String latestPublic = state.latestPublic?.version
    List<Map> stored = ((storage?.versions ?: []) as List<Map>).findAll { it.valid != false }
    boolean betaOffered = offer?.status == "UPDATE_AVAILABLE" && offer?.beta == true
    // A result about a stored build goes once the build is gone (deleted on Check for Updates, say).
    String resultBuild = state.lastResult?.build as String
    if (resultBuild && !downloadMayRun && storage != null && !stored.any { it.version == resultBuild }) {
        state.remove("lastResult")
    }

    dynamicPage(name: "mainPage", install: true, uninstall: true, refreshInterval: (op ? 3 : 0)) {
        section(sectionClass: "ps-overview") {
            // The result shares the banner's section: a section of its own leaves a gap under the banner.
            paragraph rawHtml: true, pageCss() + bannerHtml(running, latestPublic, op, storage == null) +
                (state.lastResult ? resultHtml(state.lastResult as Map) : "")
        }
        if (confirm && !op) {
            section(sectionClass: "app-ui-links ps-confirm") {
                paragraph rawHtml: true, confirmHtml(confirm, running)
                boolean needsAck = confirm.kind == "switch" && isLineDowngrade(running, confirm.target as String)
                if (needsAck) {
                    input "ackLineChange", "bool", submitOnChange: true, defaultValue: false,
                        title: "<span class='hub-text-warning font-semibold'>I have a backup and accept leaving the ${esc(lineOf(running))} line for ${esc(lineOf(confirm.target as String))}</span>"
                }
                input "confirm_${confirm.token}", "button", width: 4, disabled: needsAck && settings.ackLineChange != true,
                    title: "<i class='fa-regular fa-power-off mr-2' aria-hidden='true'></i>${confirm.kind == 'beta' ? 'Update' : 'Switch'} and restart",
                    inputClass: "app-ui-button app-ui-button-danger"
                input "cancelConfirm", "button", width: 4,
                    title: "<i class='fa-regular fa-xmark mr-2' aria-hidden='true'></i>Cancel",
                    inputClass: "app-ui-button app-ui-button-secondary"
            }
            return
        }

        section(title: "<b>Latest public release</b>", sectionClass: "app-ui-links") {
            paragraph rawHtml: true, publicHtml(running, latestPublic, lowSpace)
            input "installPublic", "button", width: 4, disabled: busy || lowSpace || (latestPublic && latestPublic == running),
                title: "<i class='fa-regular fa-cloud-arrow-down mr-2' aria-hidden='true'></i>Install latest public release",
                inputClass: "app-ui-button app-ui-button-primary"
            input "checkPublic", "button", width: 4, disabled: busy || lowSpace,
                title: "<i class='fa-regular fa-download mr-2' aria-hidden='true'></i>Download without switching",
                inputClass: "app-ui-button app-ui-button-secondary"
        }

        if (betaOffered) {
            section(title: "<b>Latest beta</b>", sectionClass: "app-ui-links") {
                paragraph rawHtml: true, betaHtml(offer)
                input "installBeta", "button", width: 4, disabled: busy || storage?.canUpdate == false,
                    title: "<i class='fa-regular fa-flask mr-2' aria-hidden='true'></i>Install beta ${esc(offer.version as String)}",
                    inputClass: "app-ui-button app-ui-button-secondary"
            }
        }

        section(title: "<b>Builds stored on this hub</b>", sectionClass: "app-ui-links") {
            if (storage == null) {
                paragraph rawHtml: true, "<div class='hub-text-danger'>The hub did not return its stored builds.</div>"
            }
            stored.sort { a, b -> cmpVersion(b.version as String, a.version as String) }.each { Map v ->
                String ver = v.version as String
                boolean isRunning = ver == running
                paragraph rawHtml: true, storedRowHtml(v, running, latestPublic), width: isRunning ? 12 : 8
                if (!isRunning) {
                    input "sw_${ver.replace('.', '_')}", "button", width: 4, disabled: busy,
                        title: "<i class='fa-regular fa-arrow-right-arrow-left mr-2' aria-hidden='true'></i>Switch to ${esc(ver)}",
                        inputClass: "app-ui-button app-ui-button-secondary"
                }
            }
        }

        String stableVersion = readStableVersion(downloadMayRun)
        List<String> lines = knownLines(HISTORY_LINES, ([running, latestPublic, stableVersion] + stored.collect { it.version as String }).findAll { it })
        List<String> back = backCatalogue(lines, lineOf(stableVersion))
        section(title: "<b>Older version lines</b>", sectionClass: "app-ui-links ps-back") {
            paragraph rawHtml: true, backHtml(stableVersion)
            if (back) {
                input "backLine", "enum", title: "Version line", options: back, width: 4, submitOnChange: false
                input "downloadLine", "button", width: 4, disabled: busy || lowSpace,
                    title: "<i class='fa-regular fa-download mr-2' aria-hidden='true'></i>Download the latest build of this line",
                    inputClass: "app-ui-button app-ui-button-secondary"
            }
        }

        section(title: "<b>Logging</b>", hideable: true, hidden: true) {
            input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (settings.debugEnable) {
                input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
            }
        }
        section {
            paragraph "<div class='text-center text-color-secondary text-xs mt-2'>Platform Switcher v${CODE_VERSION}</div>"
        }
    }
}

// ── Buttons ───────────────────────────────────────────────────────────────────────────────

void appButtonHandler(String btn) {
    checkVersion()
    logTrace "button ${btn}"
    if (btn == "cancelConfirm") {
        state.remove("confirm")
        app.updateSetting("ackLineChange", [value: "false", type: "bool"])
        return
    }
    if (btn.startsWith("confirm_")) {
        confirmed(btn.substring("confirm_".length()))
        return
    }
    state.remove("lastResult")
    String refusal = busyReason()
    if (refusal) {
        setResult(false, refusal)
        return
    }
    if (btn == "checkPublic") {
        startPublicDownload(false)
    } else if (btn == "installPublic") {
        startPublicDownload(true)
    } else if (btn == "installBeta") {
        Map offer = hubGetJson(HUB_BASE, "/hub/cloud/checkForUpdate", 10)
        if (offer?.status == "UPDATE_AVAILABLE" && offer?.beta == true && offer.version) {
            askConfirm("beta", offer.version as String, "Install beta ${offer.version}")
        } else {
            setResult(false, "The hub no longer offers a beta update.")
        }
    } else if (btn == "downloadLine") {
        startLineDownload(settings.backLine as String)
    } else if (btn.startsWith("sw_")) {
        String v = btn.substring(3).replace('_', '.')
        askConfirm("switch", v, "Switch to ${v}")
    }
}

/** Why no new action may start now, or null. Covers this app's own work and the hub's. */
private String busyReason() {
    if (state.op) return "Another action is still running."
    // setupStatus first: reading firmwareStorage during a Diagnostic Tool download makes it fail.
    Map setup = hubGetJson(diagBase(), "/setupStatus", 5)
    // No answer: a download may be running, and reading firmwareStorage now would end it.
    if (setup == null) return diagFailure("did not answer", "connect timed out")
    if (setup.inProgress == true) return "The Diagnostic Tool is already downloading a build."
    Map storage = readStorage(false)
    if (storage?.busy == true) return "The hub is busy with a platform update."
    return null
}

/** button: the label of the button that asked, so an expired question can name it. */
private void askConfirm(String kind, String target, String button) {
    if (!target) return
    state.confirm = [token: UUID.randomUUID().toString().take(8), kind: kind, target: target, at: now(), button: button]
    app.updateSetting("ackLineChange", [value: "false", type: "bool"])
}

/** The pending confirmation, or null once it is older than CONFIRM_LIMIT_MS (the builds may have moved on). */
private Map expireConfirm() {
    Map c = state.confirm
    if (c && now() - ((c.at ?: 0L) as long) > CONFIRM_LIMIT_MS) {
        state.remove("confirm")
        setResult(false, "The question about ${c.target} was left open for more than ${(int) (CONFIRM_LIMIT_MS / 60000)} minutes and closed. " +
            "Nothing changed; press \"${c.button ?: 'the button'}\" again if you still want it.")
        return null
    }
    return c
}

/** The confirm click: record the pending switch, then send the request from a later execution. */
private void confirmed(String token) {
    Map c = expireConfirm()
    state.remove("confirm")
    if (!c || c.token != token) {
        if (c || !state.lastResult) setResult(false, "That confirmation is no longer valid; start again.")
        return
    }
    String refusal = busyReason()
    if (refusal) {
        setResult(false, refusal)
        return
    }
    String running = location.hub.firmwareVersionString
    if (c.kind == "switch") {
        if (isLineDowngrade(running, c.target as String) && settings.ackLineChange != true) {
            setResult(false, "Tick the backup box before switching to another version line.")
            return
        }
        List<String> present = storedVersions()
        if (!present.contains(c.target as String)) {
            setResult(false, present ? "${c.target} is no longer stored on this hub." : diagFailure("did not list the stored builds", "connect timed out"))
            return
        }
    }
    app.updateSetting("ackLineChange", [value: "false", type: "bool"])
    String nonce = startOp(c.kind == "beta" ? "beta" : "switch", c.kind == "beta" ? "updateQueued" : "switchQueued",
        c.target as String, c.kind == "beta" ? "Starting the update to ${c.target}…" : "Switching to ${c.target}: the hub is restarting…")
    state.pendingSwitch = [from: running, to: c.target, kind: c.kind, at: now(), nonce: nonce]
    // The result arrives only through systemStart; make sure the subscription exists even if the
    // instance was never saved with Done. The app has no other subscription.
    unsubscribe()
    subscribe(location, "systemStart", "systemStartHandler")
    logCmd "${c.kind == 'beta' ? 'update' : 'switch'} ${running} -> ${c.target} in ${SWITCH_DELAY_S} s"
    runIn(SWITCH_DELAY_S, c.kind == "beta" ? "sendUpdate" : "sendSwitch", [data: [nonce: nonce]])
}

// ── Latest public release: Diagnostic Tool download ───────────────────────────────────────

private void startPublicDownload(boolean install) {
    String nonce = startOp(install ? "public" : "check", "getLatest", null, "Finding the latest public release…")
    state.op.pass = 1
    runIn(1, "sendGetLatest", [data: [nonce: nonce]])
}

void sendGetLatest(Map data) {
    checkVersion()
    if (!opMatches(data?.nonce)) return
    try {
        httpPost([uri: diagBase(), path: "/api/getLatest", contentType: "application/json", timeout: 15]) { resp ->
            logNet "getLatest: ${resp.data}"
        }
    } catch (Exception e) {
        finishOp(false, diagFailure("did not accept the download", e.message))
        return
    }
    state.op.step = "pollSetup"
    state.op.message = "Downloading the latest public release (1 to 2 minutes)…"
    runIn(5, "pollSetup")
}

void pollSetup() {
    checkVersion()
    Map op = state.op
    if (op?.step != "pollSetup") return
    asynchttpGet("setupCallback", [uri: diagBase(), path: "/setupStatus", contentType: "application/json", timeout: 15],
        [nonce: op.nonce])
}

void setupCallback(resp, Map data) {
    checkVersion()
    if (!opMatches(data?.nonce)) return
    Map op = state.op
    if (resp.hasError() || resp.status != 200) {
        logNet "setupStatus: ${resp.hasError() ? resp.getErrorMessage() : resp.status}"
        rearmOrFail(op, "pollSetup", 5, PUBLIC_DOWNLOAD_LIMIT_MS, "The download status could not be read.")
        return
    }
    Map st = parseJsonSafe(resp.data as String)
    logTrace "setupStatus ${st}"
    if (st?.inProgress == true) {
        if (st.message) op.message = "Downloading the latest public release: ${st.message}"
        rearmOrFail(op, "pollSetup", 5, PUBLIC_DOWNLOAD_LIMIT_MS, "The download was still running after 10 minutes.")
        return
    }
    String named = parseAlreadyInstalled(st?.message as String)
    if (named) {
        publicFound(named)
        return
    }
    if (st?.success != true) {
        finishOp(false, "The latest-release download failed: ${st?.message ?: 'no message'}")
        return
    }
    // A fresh download does not name the build; the second request answers "already installed X".
    if (((op.pass ?: 1) as int) >= 2) {
        finishOp(false, "The download finished but the Diagnostic Tool did not name the build: ${st.message ?: 'no message'}")
        return
    }
    op.pass = 2
    op.step = "getLatest"
    runIn(1, "sendGetLatest", [data: [nonce: op.nonce]])
}

private void publicFound(String version) {
    state.latestPublic = [version: version, at: now()]
    String running = location.hub.firmwareVersionString
    boolean install = state.op?.kind == "public"
    logInfo "latest public release: ${version}"
    if (!install) {
        state.remove("op")
        setResult(true, "The latest public release is ${version}; it is stored on this hub.", version)
    } else if (version == running) {
        finishOp(true, "This hub already runs the latest public release, ${version}.")
    } else {
        finishOp(true, null)
        askConfirm("switch", version, "Install latest public release")
    }
}

// ── Older version lines: platform download ────────────────────────────────────────────────

private void startLineDownload(String line) {
    if (!line) {
        setResult(false, "Pick a version line first.")
        return
    }
    List<String> before = storedVersions()
    String nonce = startOp("line", "downloadLine", line, "Downloading the latest ${line} build (1 to 2 minutes)…")
    state.op.before = before
    // The request blocks until the download ends; the hub goes on downloading after a client timeout.
    asynchttpGet("lineCallback", [uri: HUB_BASE, path: "/hub/advanced/downloadPlatform/${lineDigits(line)}",
                                  contentType: "text/plain", textParser: true, timeout: 150], [nonce: nonce])
}

void lineCallback(resp, Map data) {
    checkVersion()
    if (!opMatches(data?.nonce)) return
    Map op = state.op
    if (resp.hasError()) {
        logNet "downloadPlatform: ${resp.getErrorMessage()}; waiting for the build to appear"
        op.step = "pollStorage"
        runIn(10, "pollStorage")
        return
    }
    String body = (resp.data as String)?.trim()
    logNet "downloadPlatform ${op.target}: ${body}"
    if (body == "success" || body == "succeeded") {
        lineStored(op)
    } else if (body == "incorrect version") {
        finishOp(false, "The hub does not know version line ${op.target}.")
    } else {
        finishOp(false, "The hub answered \"${body ?: 'nothing'}\" for version line ${op.target}.")
    }
}

void pollStorage() {
    checkVersion()
    Map op = state.op
    if (op?.step != "pollStorage") return
    List<String> present = storedVersions()
    String found = present.find { !((op.before ?: []) as List).contains(it) && lineOf(it) == op.target }
    if (found) {
        lineStored(op)
        return
    }
    rearmOrFail(op, "pollStorage", 10, LINE_DOWNLOAD_LIMIT_MS, "No ${op.target} build appeared within 10 minutes.")
}

private void lineStored(Map op) {
    String found = storedVersions().findAll { lineOf(it) == op.target }.max { a, b -> cmpVersion(a, b) }
    state.remove("op")
    setResult(true, found ? "${found} is stored; it is in the list below." : "The download finished.", found)
}

// ── Switch and beta update: the requests that restart the hub ─────────────────────────────

/** Sent from its own execution, with nothing after it: the hub restarts under it. */
void sendSwitch(Map data) {
    if (!opMatches(data?.nonce)) return
    Map op = state.op
    op.step = "switchSent"
    runIn(SWITCH_WATCHDOG_S, "switchWatchdog", [data: [nonce: op.nonce]])
    asynchttpGet("switchCallback", [uri: diagBase(), path: "/api/switchVersion/hub-${op.target}",
                                    contentType: "application/json", timeout: 60], [nonce: op.nonce])
}

void switchCallback(resp, Map data) {
    if (!opMatches(data?.nonce)) return
    if (resp.hasError()) {
        String err = resp.getErrorMessage() ?: ""
        // A refused connection never reached the tool; anything else is the hub going down mid-reply.
        if (err.contains("connect timed out") || err.contains("Connection refused")) {
            finishOp(false, diagFailure("refused the switch", err))
        }
        return
    }
    Map d = parseJsonSafe(resp.data as String)
    if (d?.success == false || d?.success == "false") {
        finishOp(false, "The Diagnostic Tool refused the switch: ${d?.message ?: d}")
    }
}

/** The switch went out but the hub never restarted; systemStart would have cleared the operation. */
void switchWatchdog(Map data) {
    if (!opMatches(data?.nonce) || state.op.step != "switchSent") return
    finishOp(false, "The hub did not restart within ${(int) (SWITCH_WATCHDOG_S / 60)} minutes and still runs " +
        "${location.hub.firmwareVersionString}. Check the Diagnostic Tool at http://${location.hub.localIP}:8081.")
}

void sendUpdate(Map data) {
    if (!opMatches(data?.nonce)) return
    Map op = state.op
    String q = "allHubs=false&purgeLogs=false&version=${URLEncoder.encode(op.target as String, 'UTF-8')}"
    Map d = hubGetJson(HUB_BASE, "/hub/cloud/updatePlatform?${q}", 30)
    if (!(d?.success == true || d?.success == "true")) {
        finishOp(false, "The hub did not accept the update: ${d?.message ?: 'no answer'}")
        return
    }
    // success only means the request was accepted; the status shows whether the hub started.
    op.step = "pollUpdate"
    op.sentAt = now()
    op.message = "Waiting for the hub to start the update…"
    runIn(5, "pollUpdate")
}

void pollUpdate() {
    checkVersion()
    Map op = state.op
    if (op?.step != "pollUpdate") return
    Map st = hubGetJson(HUB_BASE, "/hub/cloud/checkUpdateStatus")
    String status = st?.status as String
    logTrace "checkUpdateStatus ${st}"
    if (status == "DOWNLOAD_IN_PROGRESS") {
        op.started = true
        op.message = "Downloading ${op.target}: ${st.percent ?: 0} %"
    } else if (status == "EXTRACT_IN_PROGRESS") {
        op.started = true
        op.message = "Unpacking ${op.target}…"
    } else if (status == "UPDATE_STARTED") {
        op.started = true
        op.message = "Installing ${op.target}: the hub is restarting…"
    } else if (!op.started && now() - (op.sentAt as long) > UPDATE_START_LIMIT_MS) {
        finishOp(false, "The hub did not start the update (status ${status ?: 'unknown'}).")
        return
    } else if (status && status.contains("FAIL")) {
        finishOp(false, "The update failed (status ${status}).")
        return
    }
    rearmOrFail(op, "pollUpdate", 5, UPDATE_LIMIT_MS, "The update did not finish within 30 minutes.")
}

/** The only place a switch or update reports its result: the app runs again after the restart. */
void systemStartHandler(evt) {
    checkVersion()
    Map p = state.pendingSwitch
    if (!p) {
        if (state.op) finishOp(false, "The hub restarted during the action; start it again.")
        return
    }
    String build = (evt.value ?: location.hub.firmwareVersionString) as String
    state.remove("pendingSwitch")
    state.remove("op")
    if (build == p.to) {
        logInfo "now running ${build} (was ${p.from})"
        setResult(true, "The hub now runs ${build} (was ${p.from}).")
    } else {
        logWarn "restarted on ${build}, not ${p.to}"
        setResult(false, "The hub restarted on ${build}, not ${p.to}.")
    }
}

// ── Operation bookkeeping ─────────────────────────────────────────────────────────────────

private String startOp(String kind, String step, String target, String message) {
    String nonce = UUID.randomUUID().toString().take(8)
    state.op = [kind: kind, step: step, target: target, message: message, nonce: nonce, startedAt: now()]
    state.remove("lastResult")
    return nonce
}

private boolean opMatches(Object nonce) {
    return state.op != null && nonce != null && state.op.nonce == nonce
}

private void finishOp(boolean ok, String message) {
    state.remove("op")
    // Only a switch or an update sets it, and their success is reported from systemStart.
    state.remove("pendingSwitch")
    if (message) setResult(ok, message)
}

/** build: the stored build the result is about, so the page drops it once that build is gone. */
private void setResult(boolean ok, String message, String build = null) {
    state.lastResult = [ok: ok, text: message, at: now(), build: build]
    if (ok) logInfo message else logWarn message
}

private void rearmOrFail(Map op, String handler, int seconds, long limitMs, String failure) {
    if (now() - (op.startedAt as long) > limitMs) {
        finishOp(false, failure)
        return
    }
    runIn(seconds, handler)
}

/** An operation whose handlers were lost (a reboot, a dropped job) ends on the next page view. */
private void expireOp() {
    Map op = state.op
    if (!op) return
    long age = now() - (op.startedAt as long)
    long limit = op.kind in ["switch", "beta"] ? SWITCH_RESULT_LIMIT_MS : PUBLIC_DOWNLOAD_LIMIT_MS + 60000L
    if (age > limit) {
        finishOp(false, "The last action stopped reporting and was cleared.")
    }
}

// ── HTTP helpers ──────────────────────────────────────────────────────────────────────────

/** The Diagnostic Tool at the hub's own LAN address, which an access list may name; 127.0.0.1 never is. */
private String diagBase() {
    String ip = location.hub.localIP
    return "http://${ip ?: '127.0.0.1'}:8081"
}

/** A failed Diagnostic Tool call, with the access-list cause spelled out when the connection was refused. */
private String diagFailure(String what, String error) {
    String ip = location.hub.localIP
    if (error && (error.contains("connect timed out") || error.contains("Connection refused"))) {
        return "The Diagnostic Tool (port 8081) did not answer at this hub's own address, ${ip}. " +
            "If Settings, Network limits hub access to listed addresses, add ${ip} to the list and restart the hub."
    }
    return "The Diagnostic Tool ${what}: ${error}"
}

/** A short loopback read for page renders and handlers; null on any failure. */
private Map hubGetJson(String base, String path, int timeout = 10) {
    Map result = null
    try {
        Map params = [uri: base, path: path, contentType: "application/json", timeout: timeout]
        int q = path.indexOf("?")
        if (q >= 0) {
            params.path = path.substring(0, q)
            params.queryString = path.substring(q + 1)
        }
        httpGet(params) { resp ->
            if (resp.status == 200 && resp.data instanceof Map) result = (Map) resp.data
        }
    } catch (Exception e) {
        logNet "GET ${path}: ${e.message}"
    }
    return result
}

/**
 * The platform's stored-build list, or the copy saved at the last read when a download may be
 * running: a firmwareStorage read during a Diagnostic Tool download resets it to 0 % and makes
 * it fail ("Update failed, please try again").
 */
private Map readStorage(boolean downloadMayRun) {
    if (downloadMayRun) return state.storageCache as Map
    Map storage = hubGetJson(HUB_BASE, "/hub/cloud/firmwareStorage")
    if (storage != null) state.storageCache = storage
    return storage
}

/**
 * The Diagnostic Tool's latest stable release (stableVersion in /api/hubInfo), which sets the back catalogue.
 * Read only when no download may run, since a hubInfo read during one is untested; otherwise the saved copy.
 */
private String readStableVersion(boolean downloadMayRun) {
    if (!downloadMayRun) {
        try {
            httpPost([uri: diagBase(), path: "/api/hubInfo", contentType: "application/json", timeout: 5]) { resp ->
                if (resp.data instanceof Map && resp.data.stableVersion) {
                    state.stableVersion = [version: (resp.data.stableVersion as String).trim(), at: now()]
                }
            }
        } catch (Exception e) {
            logNet "hubInfo: ${e.message}"
        }
    }
    return state.stableVersion?.version as String
}

/** Stored builds from the Diagnostic Tool, safe to poll while a build downloads. Includes the running build. */
private List<String> storedVersions() {
    List<String> out = []
    try {
        httpPost([uri: diagBase(), path: "/api/versions", contentType: "application/json", timeout: 10]) { resp ->
            if (resp.data instanceof Map) {
                Map d = (Map) resp.data
                (((d.hubList ?: []) as List) + [d.currentVersionExecuting]).each { Object v ->
                    String s = v as String
                    if (s) out << (s.startsWith("hub-") ? s.substring(4) : s)
                }
            }
        }
    } catch (Exception e) {
        logNet "versions: ${e.message}"
    }
    return out
}

private Map parseJsonSafe(String raw) {
    if (!raw) return null
    try {
        Object o = parseJson(raw)
        return o instanceof Map ? (Map) o : null
    } catch (Exception e) {
        return null
    }
}

// ── Pure helpers (tested off the hub: tests/test-switcher-core.groovy) ────────────────────

static int cmpVersion(String a, String b) {
    List<Integer> x = (a ?: "").tokenize(".").collect { it.isInteger() ? it.toInteger() : 0 }
    List<Integer> y = (b ?: "").tokenize(".").collect { it.isInteger() ? it.toInteger() : 0 }
    for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
        int c = (i < x.size() ? x[i] : 0) <=> (i < y.size() ? y[i] : 0)
        if (c != 0) return c
    }
    return 0
}

static String lineOf(String build) {
    List<String> p = (build ?: "").tokenize(".")
    return p.size() >= 3 ? p[0..2].join(".") : null
}

/** A switch to an older version line, as opposed to an older build of the same line. */
static boolean isLineDowngrade(String from, String to) {
    String a = lineOf(from), b = lineOf(to)
    return a != null && b != null && cmpVersion(b, a) < 0
}

static String lineDigits(String line) {
    return (line ?: "").replace(".", "")
}

/** Every version line: the history list, the lines of the given builds, and the gaps between them within one minor release. */
static List<String> knownLines(List<String> history, List<String> builds) {
    Set<String> lines = new LinkedHashSet<String>(history)
    builds.each { String b -> String l = lineOf(b); if (l) lines << l }
    Map<String, Integer> top = [:]
    lines.each { String l ->
        List<String> p = l.tokenize(".")
        String mm = "${p[0]}.${p[1]}"
        int patch = p[2].isInteger() ? p[2].toInteger() : 0
        if (!top.containsKey(mm) || top[mm] < patch) top[mm] = patch
    }
    top.each { String mm, Integer maxPatch -> (0..maxPatch).each { int n -> lines << "${mm}.${n}".toString() } }
    return lines.findAll { String l -> history.contains(l) || cmpVersion(l, history.last()) > 0 }
        .sort { String a, String b -> cmpVersion(a, b) }
}

/** The back catalogue, newest first: the lines older than the stable line, the line of the Diagnostic Tool's latest stable release. */
static List<String> backCatalogue(List<String> lines, String stableLine) {
    if (!stableLine) return []
    return lines.findAll { cmpVersion(it, stableLine) < 0 }.reverse()
}

static String parseAlreadyInstalled(String message) {
    java.util.regex.Matcher m = (message ?: "") =~ /Latest version (\S+) is already installed/
    return m.find() ? m.group(1) : null
}

static String esc(String s) {
    return (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}

// ── HTML ──────────────────────────────────────────────────────────────────────────────────

private String pageCss() {
    return """<style>
  #formApp .form > div:has(> h3:empty):has(+ .ps-overview) { display: none; }
  #formApp:has(.ps-confirm) #fieldsetAppButtons button[value='Done'] { display: none !important; }
  .ps-row { overflow-wrap: anywhere; }
  /* The line picker has a label above it; line the button up with the picker, not the label. */
  .ps-back .mdl-cell:has(> button) { display: flex; align-items: flex-end; }
</style>"""
}

private String bannerHtml(String running, String latestPublic, Map op, boolean storageMissing) {
    String tone, icon, iconColor, title, summary
    if (op) {
        tone = "p-message-info"; icon = "pi pi-spin pi-spinner"; iconColor = "hub-text-link"
        title = esc(op.message as String)
        summary = "This page refreshes by itself."
    } else if (storageMissing) {
        tone = "p-message-warn"; icon = "fa-solid fa-exclamation-triangle"; iconColor = "hub-text-warning"
        title = "Running ${esc(running)}"
        summary = "The hub's firmware storage did not answer."
    } else {
        tone = "p-message-success"; icon = "pi pi-check-circle"; iconColor = "hub-text-success"
        title = "Running ${esc(running)}"
        summary = latestPublic ? "Latest public release: ${esc(latestPublic)}" : "Latest public release not checked yet"
    }
    return """
<div class='flex align-items-center justify-content-between gap-3 p-message ${tone} border-round p-3'>
  <div class='flex align-items-center gap-3 min-w-0'>
    <i class='${icon} ${iconColor} text-xl flex-shrink-0' aria-hidden='true'></i>
    <div class='min-w-0'>
      <div class='font-semibold'>${title}</div>
      <div class='text-color-secondary mt-1' style='font-size:14px;'>${summary}</div>
    </div>
  </div>
  <a href='/logs?tab=past&amp;appId=${app.id}' target='_blank' class='hub-text-link font-semibold white-space-nowrap no-underline'>
    View logs <i class='fa-regular fa-arrow-up-right-from-square'></i>
  </a>
</div>"""
}

private String resultHtml(Map r) {
    String cls = r.ok ? "hub-text-success" : "hub-text-danger"
    String icon = r.ok ? "pi pi-check" : "pi pi-exclamation-circle"
    String when = r.at ? new Date(r.at as long).format("HH:mm", location.timeZone) : ""
    return "<div class='${cls} mt-3'><i class='${icon} mr-2' aria-hidden='true'></i>${esc(r.text as String)}" +
        (when ? " <span class='text-color-secondary'>(${when})</span>" : "") + "</div>"
}

private String publicHtml(String running, String latestPublic, boolean lowSpace) {
    String s = "<div class='text-color-secondary'>Install downloads the latest public release through the hub's Diagnostic Tool if it is not stored yet, then asks before switching to it; the switch can go to an older or a newer build than the running one. Download without switching only stores it and shows which build it is. Either way the hub stays in the beta program.</div>"
    if (latestPublic) {
        String when = state.latestPublic?.at ? new Date(state.latestPublic.at as long).format("yyyy-MM-dd HH:mm", location.timeZone) : ""
        s += "<div class='mt-2'>Latest public release: <b>${esc(latestPublic)}</b>${latestPublic == running ? ' (running)' : ''} <span class='text-color-secondary'>checked ${esc(when)}</span></div>"
    }
    if (lowSpace) s += "<div class='hub-text-warning mt-2'>Disk space is low. Remove old firmware on Settings, Check for Updates, before downloading.</div>"
    return s
}

private String betaHtml(Map offer) {
    String notes = offer.releaseNotesUrl ? " <a href='${esc(offer.releaseNotesUrl as String)}' target='_blank' class='hub-text-link'>Release notes <i class='fa-regular fa-arrow-up-right-from-square'></i></a>" : ""
    return "<div class='text-color-secondary'>The hub offers beta ${esc(offer.version as String)}. The update installs on this hub only, and may remove an older stored build that is not protected.${notes}</div>"
}

private String storedRowHtml(Map v, String running, String latestPublic) {
    String ver = v.version as String
    List<String> tags = []
    if (ver == running) tags << "<span class='hub-text-success font-semibold'>Running</span>"
    else tags << "<span class='text-color-secondary'>${cmpVersion(ver, running) < 0 ? 'Older' : 'Newer'}</span>"
    if (ver == latestPublic) tags << "<span class='hub-text-link font-semibold'>Latest public</span>"
    if (v.protectionReason == ROLLBACK_REASON) tags << "<span class='hub-text-warning'>Protected (rollback)</span>"
    return "<div class='ps-row flex align-items-center gap-3 border-1 surface-border border-round px-3 py-2'>" +
        "<span class='font-semibold text-color'>${esc(ver)}</span>${tags.join(' &middot; ')}</div>"
}

private String backHtml(String stableVersion) {
    String s = "<div class='text-color-secondary'>Stores the latest build of an older line so you can switch to it above."
    if (stableVersion) {
        s += " The Diagnostic Tool lists ${esc(stableVersion)} as the latest stable release, so ${esc(lineOf(stableVersion))} and newer lines are not served here."
        return s + " A download takes 1 to 2 minutes.</div>"
    }
    return s + "</div><div class='hub-text-warning mt-2'>The Diagnostic Tool did not report its latest stable release, so no older line is offered. Reload the page to try again.</div>"
}

private String confirmHtml(Map c, String running) {
    String target = c.target as String
    String ip = location.hub.localIP
    String diag = "<a class='hub-text-link' href='http://${esc(ip)}:8081' target='_blank'>http://${esc(ip)}:8081</a>"
    String backup = "<a class='hub-text-link' href='/hub/backup' target='_blank'>Backup and Restore <i class='fa-regular fa-arrow-up-right-from-square'></i></a>"
    String what
    List<String> warnings = []
    boolean lineChange = false
    if (c.kind == "beta") {
        what = "Update this hub to beta <b>${esc(target)}</b>?"
        warnings << "The update may remove an older stored build that is not protected."
    } else {
        boolean older = cmpVersion(target, running) < 0
        what = "Switch this hub from <b>${esc(running)}</b> to <b>${esc(target)}</b>, ${older ? 'a downgrade' : 'an upgrade'}?"
        lineChange = isLineDowngrade(running, target)
        if (lineChange) {
            warnings << "This leaves the ${esc(lineOf(running))} line for the older ${esc(lineOf(target))} line. " +
                "Apps and drivers that need a newer platform may stop working."
        }
        if (cmpVersion(target, STORAGE_LIST_SINCE) < 0) {
            warnings << "On ${esc(target)} this app cannot list stored builds (it needs ${STORAGE_LIST_SINCE} or later). " +
                "To come back, use the Diagnostic Tool at ${diag}."
        }
    }
    List<String> lines = []
    lines << "<b>Before:</b> take a backup on ${backup}${lineChange ? ', then turn on the switch below' : ''}."
    lines << "<b>During:</b> the hub restarts and is unreachable for a few minutes. This page shows the result once the hub is back."
    lines << "<b>If the hub does not come back:</b> open the Diagnostic Tool at ${diag}."
    if (c.at) {
        String until = new Date((c.at as long) + CONFIRM_LIMIT_MS).format("HH:mm", location.timeZone)
        String verb = c.kind == "beta" ? "update" : "switch"
        lines << "<span class='text-color-secondary'>Answer by ${until}. After that this question closes and nothing changes; " +
            "to ${verb} later, press <b>${esc((c.button ?: 'the button') as String)}</b> again.</span>"
    }
    return """
<div class='p-message p-message-warn border-round p-3'>
  <div class='font-semibold mb-2'>${what}</div>
  ${warnings.collect { "<div class='hub-text-warning font-semibold mb-2'>${it}</div>" }.join('\n  ')}
  ${lines.collect { "<div class='mb-1'>${it}</div>" }.join('\n  ')}
</div>"""
}

// ── Logging (shared blocks) ───────────────────────────────────────────────────────────────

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
