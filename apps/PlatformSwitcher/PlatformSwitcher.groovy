// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 Platform Version Switcher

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

@Field static final String CODE_VERSION = "0.1.5"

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
    name: "Platform Version Switcher",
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
    page(name: "historyPage")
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

/** unschedule() in updated() drops a running poll and the switch watchdog; arm them again. A queued switch is not re-armed. */
private void resumeOp() {
    Map op = state.op
    if (!op) return
    switch (op.step) {
        case "getLatest": runIn(1, "sendGetLatest", [data: [nonce: op.nonce]]); break
        case "pollSetup": runIn(5, "pollSetup"); break
        case "pollStorage": runIn(10, "pollStorage"); break
        case "pollUpdate": runIn(5, "pollUpdate"); break
        case "switchSent":
            long left = SWITCH_WATCHDOG_S - (long) ((now() - (op.startedAt as long)) / 1000)
            runIn(Math.max(left, 1L), "switchWatchdog", [data: [nonce: op.nonce]])
            break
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
    // A non-beta offer is a public release (2.5.3.158 was offered with beta false once Hubitat released it).
    if (offer?.status == "UPDATE_AVAILABLE" && offer?.beta == false && offer.version &&
            cmpVersion(offer.version as String, state.latestPublic?.version as String) > 0) {
        state.latestPublic = [version: offer.version as String, at: now()]
        logInfo "latest public release: ${offer.version} (offered by Check for Updates)"
    }
    String latestPublic = state.latestPublic?.version
    List<Map> stored = ((storage?.versions ?: []) as List<Map>).findAll { it.valid != false }
    boolean betaOffered = offer?.status == "UPDATE_AVAILABLE" && offer?.beta == true
    // A result about a stored build goes once the build is gone (deleted on Check for Updates, say).
    String resultBuild = state.lastResult?.build as String
    if (resultBuild && !downloadMayRun && storage != null && !stored.any { it.version == resultBuild }) {
        state.remove("lastResult")
    }
    // Back on the target but the hub has not yet told the app it started (seen 14 s after the page returned).
    if (op && op.step in ["switchSent", "pollUpdate"] && running == op.target) {
        op = op + [message: "The hub is back on ${running}; finishing its startup…", back: true]
    }

    dynamicPage(name: "mainPage", install: true, uninstall: true, refreshInterval: (op ? 3 : 0)) {
        section(sectionClass: "ps-overview") {
            // The result shares the banner's section: a section of its own leaves a gap under the banner.
            // The progress text shares it too, for the same reason.
            paragraph rawHtml: true, pageCss() + bannerHtml(running, latestPublic, betaOffered ? offer.version as String : null, op, storage == null) +
                (op ? "<div class='ps-progress mt-3'>${progressHtml(op)}</div>" : (state.lastResult ? resultHtml(state.lastResult as Map) : ""))
        }
        // While an action runs, the page is only its progress: the other buttons are disabled anyway,
        // and a short page keeps the banner in view whichever button started the action.
        if (op) {
            boolean queued = op.step in ["switchQueued", "updateQueued"]
            section(sectionClass: "app-ui-links") {
                input "stopOp", "button", width: 4,
                    title: "<i class='fa-regular fa-xmark mr-2' aria-hidden='true'></i>${queued ? 'Cancel' : 'Stop waiting'}",
                    inputClass: "app-ui-button app-ui-button-secondary"
                paragraph rawHtml: true, "<span class='text-color-secondary'>${stopHelp(op)}</span>" +
                    (op.kind in ["switch", "beta"] ? restartWatchHtml(op) : "")
            }
            return
        }
        if (confirm) {
            section(sectionClass: "app-ui-links ps-confirm") {
                paragraph rawHtml: true, confirmHtml(confirm, running)
                boolean needsAck = confirm.kind in ["switch", "public"] && confirm.target && isLineDowngrade(running, confirm.target as String)
                if (needsAck) {
                    input "ackLineChange", "bool", submitOnChange: true, defaultValue: false,
                        title: "<span class='hub-text-warning font-semibold'>I have a backup and accept leaving the ${esc(lineOf(running))} line for ${esc(lineOf(confirm.target as String))}</span>"
                }
                input "confirm_${confirm.token}", "button", width: 4, disabled: needsAck && settings.ackLineChange != true,
                    title: "<i class='fa-regular fa-power-off mr-2' aria-hidden='true'></i>${confirm.kind == 'beta' ? 'Update' : confirm.kind == 'public' ? 'Download, switch' : 'Switch'} and restart",
                    inputClass: "app-ui-button app-ui-button-danger"
                input "cancelConfirm", "button", width: 4,
                    title: "<i class='fa-regular fa-xmark mr-2' aria-hidden='true'></i>Cancel",
                    inputClass: "app-ui-button app-ui-button-secondary"
            }
            return
        }

        section(title: "<b>Latest public release</b>", sectionClass: "app-ui-links") {
            paragraph rawHtml: true, publicHtml(running, latestPublic, lowSpace, stored.any { it.version == latestPublic })
            if (latestPublic && latestPublic == running) {
                // Nothing to install: a disabled primary button still looks like an offer.
                input "checkPublic", "button", width: 4, disabled: busy || lowSpace,
                    title: "<i class='fa-regular fa-arrows-rotate mr-2' aria-hidden='true'></i>Check again",
                    inputClass: "app-ui-button app-ui-button-secondary"
            } else {
                input "installPublic", "button", width: 4, disabled: busy || lowSpace,
                    title: "<i class='fa-regular fa-cloud-arrow-down mr-2' aria-hidden='true'></i>Install latest public release",
                    inputClass: "app-ui-button app-ui-button-primary"
                input "checkPublic", "button", width: 4, disabled: busy || lowSpace,
                    title: "<i class='fa-regular fa-download mr-2' aria-hidden='true'></i>Download without switching",
                    inputClass: "app-ui-button app-ui-button-secondary"
            }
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
                // Every row is as wide as the others; the running build gets an empty cell where the button goes.
                paragraph rawHtml: true, storedRowHtml(v, running, latestPublic), width: 8
                if (isRunning) {
                    paragraph "", width: 4
                } else {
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

        section(title: "<b>Build history</b>") {
            href "historyPage", title: "Builds this hub has run",
                description: "From when to when, read from the hub's events"
        }

        section(title: "<b>Logging</b>", hideable: true, hidden: true) {
            input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (settings.debugEnable) {
                input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
            }
        }
        section {
            paragraph rawHtml: true, "<div class='text-center text-color-secondary text-xs mt-2'>Platform Version Switcher v${CODE_VERSION}</div>" +
                focusRefreshHtml()
        }
    }
}

/**
 * The idle page is drawn once and goes stale (the latest public release, the stored builds, an offer). Like
 * refetch-on-focus in web apps, it reloads when the tab comes back into view or focus after a minute or more.
 * Only on the idle page: an action or a confirm has its own refresh or must not be reloaded.
 */
private String focusRefreshHtml() {
    return """<script>
(function () {
  var drawn = Date.now();
  if (window.psFocusRefresh) { window.psFocusRefresh.drawn = drawn; return; }
  var f = window.psFocusRefresh = { drawn: drawn };
  function back() {
    if (document.visibilityState !== 'visible' || Date.now() - f.drawn < 60000) return;
    if (!document.querySelector('.ps-overview') || document.querySelector('.ps-confirm, .ps-progress')) return;
    location.reload();
  }
  document.addEventListener('visibilitychange', back);
  window.addEventListener('focus', back);
})();
</script>"""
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
    if (btn == "stopOp") {
        stopOp()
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
        // Ask before anything is downloaded. A stored latest release is a plain switch.
        String lp = state.latestPublic?.version as String
        String running = location.hub.firmwareVersionString
        if (lp && lp != running && storedVersions().contains(lp)) askConfirm("switch", lp, "Install latest public release")
        else askConfirm("public", lp ?: "", "Install latest public release")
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
    if (!target && kind != "public") return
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
    if (c.kind == "public") {
        boolean ack = settings.ackLineChange == true
        if (c.target && isLineDowngrade(running, c.target as String) && !ack) {
            setResult(false, "Tick the backup box before switching to another version line.")
            return
        }
        app.updateSetting("ackLineChange", [value: "false", type: "bool"])
        startPublicDownload(true)
        state.op.ack = ack
        return
    }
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
    startSwitch(c.kind as String, c.target as String)
}

/** Queue a confirmed switch or update; the request goes out from a later execution. */
private void startSwitch(String kind, String target) {
    String running = location.hub.firmwareVersionString
    String nonce = startOp(kind == "beta" ? "beta" : "switch", kind == "beta" ? "updateQueued" : "switchQueued",
        target, kind == "beta" ? "Starting the update to ${target}…" : "Switching to ${target}: the hub is restarting…")
    state.pendingSwitch = [from: running, to: target, kind: kind, at: now(), nonce: nonce]
    // The result arrives only through systemStart; make sure the subscription exists even if the
    // instance was never saved with Done. The app has no other subscription.
    unsubscribe()
    subscribe(location, "systemStart", "systemStartHandler")
    logCmd "${kind == 'beta' ? 'update' : 'switch'} ${running} -> ${target} in ${SWITCH_DELAY_S} s"
    runIn(SWITCH_DELAY_S, kind == "beta" ? "sendUpdate" : "sendSwitch", [data: [nonce: nonce]])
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
    } else if (isLineDowngrade(running, version) && state.op?.ack != true) {
        // Found on an older line than the user agreed to leave: ask again, with the backup box.
        finishOp(true, null)
        askConfirm("switch", version, "Install latest public release")
    } else {
        // Already confirmed before the download.
        finishOp(true, null)
        startSwitch("switch", version)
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
    // The Diagnostic Tool serves an older line's latest build, a public release.
    if (found) state.publicBuilds = (((state.publicBuilds ?: []) as List) + [found]).unique()
    setResult(true, found ? "${found} is stored; it is in the list below." : "The download finished.", found)
}

// ── Switch and beta update: the requests that restart the hub ─────────────────────────────

/** Sent from its own execution, with nothing after it: the hub restarts under it. */
void sendSwitch(Map data) {
    if (!opMatches(data?.nonce)) return
    Map op = state.op
    // The tool answers 401 to a switch without its login, as its own page does it.
    Map login = diagLogin()
    if (login.error) {
        finishOp(false, diagFailure("refused its login", login.error as String))
        return
    }
    op.step = "switchSent"
    runIn(SWITCH_WATCHDOG_S, "switchWatchdog", [data: [nonce: op.nonce]])
    asynchttpGet("switchCallback", [uri: diagBase(), path: "/api/switchVersion/hub-${op.target}",
                                    headers: [Authorization: "Basic ${login.token}"],
                                    contentType: "application/json", timeout: 60], [nonce: op.nonce])
}

void switchCallback(resp, Map data) {
    if (!opMatches(data?.nonce)) return
    // Always logged: when a switch does not happen, this answer is the only trace of why.
    logInfo "switchVersion answered: ${resp.hasError() ? 'error ' + resp.getErrorMessage() : 'HTTP ' + resp.status + ' ' + resp.data}"
    if (resp.hasError()) {
        String err = resp.getErrorMessage() ?: ""
        // A refused connection or an HTTP error status is a refusal; anything else is the hub going down mid-reply.
        int status = (resp.status ?: 0) as int
        if (err.contains("connect timed out") || err.contains("Connection refused")) {
            finishOp(false, diagFailure("refused the switch", err))
        } else if (status >= 400 && status < 600) {
            finishOp(false, "The Diagnostic Tool refused the switch (HTTP ${status} ${err}). Nothing changed.")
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
        // The page then moves to the hub's own restart page, as Settings, Check for Updates does.
        op.started = true
        op.applying = true
        op.message = "Installing ${op.target}: the hub is restarting…"
    } else if (status == "UPDATE_CANCELED" || status == "CANCELING_UPDATE") {
        // Cancelled on Settings, Check for Updates (/hub/cloud/clearUpdateStatus).
        finishOp(false, "The update to ${op.target} was cancelled; the hub stays on ${location.hub.firmwareVersionString}.")
        return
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

/**
 * The page's way out of a running action. Before a switch or update is sent it is a real cancel;
 * after that the app only stops watching, since neither the tool nor the hub can be told to stop.
 */
/** What the stop button can and cannot do at the action's current step, shown beside it. */
private String stopHelp(Map op) {
    String target = esc(op.target as String)
    switch (op.step) {
        case "switchQueued":
        case "updateQueued":
            return "Cancel: nothing has been sent yet, so the hub stays as it is."
        case "switchSent":
            return "The switch request has been sent and cannot be called back. Stop waiting only ends this page's watch: " +
                "if the hub then restarts on ${target}, that is this request."
        case "pollUpdate":
            if (op.applying) return "The hub is installing ${target} and restarting; this can no longer be stopped."
            return "Stop waiting only ends this page's watch; the update goes on. To cancel the download, use " +
                "<a class='hub-text-link' href='/hub/platformUpdate' target='_blank'>Settings, Check for Updates</a>, which shows Cancel update while it runs."
        default:
            if (op.kind == "public") {
                return "The download runs in the hub and cannot be stopped from here. Stop waiting ends this page's watch, " +
                    "and the hub does not switch: if the download finishes, the build shows in the stored list."
            }
            return "The download runs in the hub and cannot be stopped from here. Stop waiting only ends this page's watch: " +
                "if the download finishes, the build shows in the stored list."
    }
}

private void stopOp() {
    Map op = state.op
    if (!op) return
    ["sendGetLatest", "pollSetup", "pollStorage", "sendSwitch", "switchWatchdog", "sendUpdate", "pollUpdate"].each { unschedule(it) }
    String target = op.target as String
    String msg
    switch (op.step) {
        case "switchQueued":
        case "updateQueued":
            msg = "Cancelled before anything was sent. The hub still runs ${location.hub.firmwareVersionString}."
            break
        case "switchSent":
            msg = "Stopped waiting for the switch to ${target}. The hub still runs ${location.hub.firmwareVersionString}; " +
                "if it restarts on ${target} later, that was this request."
            break
        case "pollUpdate":
            msg = "Stopped watching the update to ${target}. The hub may still install it and restart."
            break
        default:
            if (op.kind == "public") {
                msg = "Stopped: the hub does not switch. It may still finish the download; the build then shows in the list."
                break
            }
            msg = "Stopped watching the download. The hub may still finish it; the build then shows in the list."
    }
    finishOp(false, msg)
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

/**
 * The Diagnostic Tool's login, as its page does it: POST /newLogin with the hub's MAC, upper case without
 * colons, from /hub/details/json. Returns [token: …] or [error: …]; the token is never logged.
 */
private Map diagLogin() {
    String mac = hubGetJson(HUB_BASE, "/hub/details/json")?.macAddress as String
    if (!mac) return [error: "this hub's MAC address could not be read from Hub Details"]
    Map out = [error: "no answer"]
    try {
        httpPost([uri: diagBase(), path: "/newLogin", requestContentType: "application/x-www-form-urlencoded",
                  contentType: "text/plain", body: mac.toUpperCase().replace(":", ""), timeout: 10]) { resp ->
            Map d = parseJsonSafe(resp.data instanceof String ? (String) resp.data : resp.data?.text as String)
            out = (d?.success == true && d.message) ? [token: d.message as String] : [error: "login answered success=${d?.success}"]
        }
    } catch (Exception e) {
        out = [error: e.message]
    }
    return out
}

/** A short loopback read for page renders and handlers; null on any failure. */
/** A JSON list from the main platform (hubGetJson takes only a Map); null when it does not answer one. */
private List hubGetJsonList(String path, int timeout = 10) {
    List result = null
    try {
        httpGet([uri: HUB_BASE, path: path, contentType: "application/json", timeout: timeout]) { resp ->
            if (resp.status == 200 && resp.data instanceof List) result = (List) resp.data
        }
    } catch (Exception e) {
        logNet "GET ${path}: ${e.message}"
    }
    return result
}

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

/** The banner's standing: "update" when a newer public release or a beta is offered, "unknown" before the
 *  latest public release is checked, else "current". */
static String standingOf(String running, String latestPublic, String betaOffer) {
    if ((latestPublic && cmpVersion(latestPublic, running) > 0) || betaOffer) return "update"
    return latestPublic ? "current" : "unknown"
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

// ── Build history ─────────────────────────────────────────────────────────────────────────

Map historyPage() {
    String running = location.hub.firmwareVersionString
    List rows = hubGetJsonList("/hub/eventsJson")
    dynamicPage(name: "historyPage", title: "Build history", install: false, uninstall: false) {
        section {
            if (rows == null) {
                paragraph rawHtml: true, "<div class='hub-text-danger'>The hub did not return its events.</div>"
                return
            }
            List<Map> periods = buildPeriods(rows as List<Map>, running)
            paragraph rawHtml: true, historyHtml(periods, rows as List<Map>)
        }
    }
}

private String historyHtml(List<Map> periods, List<Map> rows) {
    TimeZone tz = location.timeZone
    Closure fmt = { Long ms -> ms == null ? "" : new Date(ms).format("yyyy-MM-dd HH:mm", tz) }
    Long oldestStart = rows.findAll { it.name == "systemStart" && isBuild(it.value as String) }
        .collect { eventMs(it.date as String) }.findAll { it != null }.min() as Long
    Long oldestAny = periods ? (periods.collect { it.from as Long }.findAll { it != null }.min() as Long) : null
    Map howText = [update: "Hub update", switch: "Switch or restore", unknown: ""]
    StringBuilder sb = new StringBuilder()
    sb << "<p>Each row is a build the hub ran, newest first. It comes from the hub's own events, which keep a set " +
        "number of each kind and none older than the hub's event age limit, so the history goes back only as far as they do. " +
        "A duration includes the few minutes of each restart.</p>"
    if (oldestStart != null && periods.any { it.from != null && (it.from as long) < oldestStart }) {
        sb << "<p>Before ${esc(fmt(oldestStart))} only the hub's own updates are recorded: a switch or restore " +
            "through the Diagnostic Tool (all of this app's switches) is not visible there.</p>"
    }
    if (!periods) { sb << "<p>No build changes are recorded.</p>"; return sb.toString() }
    sb << "<table class='ps-history'><thead><tr><th>Build</th><th>From</th><th>To</th><th>Duration</th><th>How</th></tr></thead><tbody>"
    long nowMs = new Date().time
    periods.each { Map p ->
        String to = p.open ? "running" : p.to == null ? "unknown" :
            (p.unrecorded ? "${fmt(p.to as Long)}, then a build not recorded" : fmt(p.to as Long))
        Long end = p.open ? nowMs : p.to as Long
        String dur = (p.from != null && end != null) ? formatDuration(end - (p.from as long)) : ""
        String from = p.from == null ? "unknown" : fmt(p.from as Long)
        sb << "<tr><td class='font-semibold'>${esc(p.build as String)}</td><td>${esc(from)}</td><td>${esc(to)}</td>" +
            "<td>${esc(dur)}</td><td>${esc(howText[p.how as String] ?: '')}</td></tr>"
    }
    sb << "</tbody></table>"
    if (oldestAny != null) sb << "<p class='text-color-secondary mt-2'>Unknown before ${esc(fmt(oldestAny))}.</p>"
    return """<style>
  .ps-history { border-collapse: collapse; width: 100%; }
  .ps-history th, .ps-history td { text-align: left; padding: .35rem .75rem .35rem 0; border-bottom: 1px solid var(--surface-border, #444); }
</style>""" + sb.toString()
}

static boolean isBuild(String v) { return v != null && v ==~ /\d+\.\d+\.\d+\.\d+/ }

/** An event date as /hub/eventsJson gives it ("2026-12-22T09:50:20.745-0500") in ms; null if unreadable. */
static Long eventMs(String d) {
    if (!d) return null
    try { return new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ").parse(d).time } catch (Exception e) { return null }
}

/**
 * The builds the hub ran, newest first, from its systemStart and update events: a period starts at the first
 * row naming a build other than the current one. Each is [build, from, to, how, open, unrecorded]; from and
 * to are ms, to is null for the open period. how is "update" when an update row starts it (the hub's own
 * updater, about 2 min before the restart), "switch" for a systemStart alone (a Diagnostic Tool switch or
 * restore), "unknown" for the running build added when no row names it. Before the oldest systemStart row
 * only update rows exist; an update there to the current build means the hub ran a build in between that no
 * row shows, so the period ends "unrecorded" and a new one starts.
 */
static List<Map> buildPeriods(List<Map> rows, String running) {
    List<Map> evs = rows.findAll { (it.name == "systemStart" || it.name == "update") && isBuild(it.value as String) &&
            (it.source == null || it.source == "HUB") }
        .collect { [name: it.name, build: it.value as String, ms: eventMs(it.date as String)] }
        .findAll { it.ms != null }
        .sort { a, b -> (a.ms as long) <=> (b.ms as long) ?: (a.name == "update" ? -1 : 1) }
    Long firstStart = evs.find { it.name == "systemStart" }?.ms as Long
    List<Map> out = []
    Map cur = null
    evs.each { Map e ->
        boolean beforeStarts = firstStart == null || (e.ms as long) < firstStart
        boolean repeat = cur != null && e.build == cur.build
        if (repeat && !(e.name == "update" && beforeStarts)) return
        if (cur != null) {
            cur.to = e.ms
            if (repeat) cur.unrecorded = true
        }
        cur = [build: e.build, from: e.ms, to: null, how: e.name == "update" ? "update" : "switch", open: false, unrecorded: false]
        out << cur
    }
    if (cur != null && running && cur.build != running) {
        cur.to = null
        out << [build: running, from: null, to: null, how: "unknown", open: true, unrecorded: false]
    } else if (cur != null) {
        cur.open = true
    } else if (running) {
        out << [build: running, from: null, to: null, how: "unknown", open: true, unrecorded: false]
    }
    return out.reverse()
}

/** A duration for the history table: "2 d 4 h", "3 h 12 min", "7 min". */
static String formatDuration(long ms) {
    long min = Math.max(0L, ms) / 60000L
    long d = min / 1440L, h = (min % 1440L) / 60L, m = min % 60L
    if (d > 0) return "${d} d ${h} h"
    if (h > 0) return "${h} h ${m} min"
    return "${m} min"
}

// ── HTML ──────────────────────────────────────────────────────────────────────────────────

private String pageCss() {
    return """<style>
  #formApp .form > div:has(> h3:empty):has(+ .ps-overview) { display: none; }
  /* Done saves the settings, which cancels a switch still waiting to go out. */
  #formApp:has(.ps-confirm) #fieldsetAppButtons button[value='Done'],
  #formApp:has(.ps-progress) #fieldsetAppButtons button[value='Done'] { display: none !important; }
  /* The hub's styles leave a disabled button in full colour, so it still reads as an offer. */
  #formApp .app-ui-button:disabled { opacity: .4; cursor: not-allowed; }
  .ps-row { overflow-wrap: anywhere; }
  /* The line picker has a label above it; line the button up with the picker, not the label. */
  .ps-back .mdl-cell:has(> button) { display: flex; align-items: flex-end; }
</style>"""
}

/**
 * Green only when nothing newer is known: a newer public release or a beta offer turns it blue, and so
 * does an unchecked latest public release, which leaves the hub's standing unknown.
 */
private String bannerHtml(String running, String latestPublic, String betaOffer, Map op, boolean storageMissing) {
    String tone, icon, iconColor, title, summary
    String standing = standingOf(running, latestPublic, betaOffer)
    boolean publicNewer = latestPublic && cmpVersion(latestPublic, running) > 0
    if (op) {
        tone = "p-message-info"; icon = "pi pi-spin pi-spinner"; iconColor = "hub-text-link"
        title = esc(op.message as String)
        summary = "This page refreshes by itself."
    } else if (storageMissing) {
        tone = "p-message-warn"; icon = "fa-solid fa-exclamation-triangle"; iconColor = "hub-text-warning"
        title = "Running ${esc(running)}"
        summary = "The hub's firmware storage did not answer."
    } else if (standing == "update") {
        tone = "p-message-info"; icon = "fa-solid fa-circle-arrow-up"; iconColor = "hub-text-link"
        List<String> avail = []
        if (publicNewer) avail << "public release ${esc(latestPublic)}"
        if (betaOffer) avail << "beta ${esc(betaOffer)}"
        title = "Update available: ${avail.join(' and ')}"
        summary = "Running ${esc(running)}" + (latestPublic && !publicNewer ? " · Latest public release: ${esc(latestPublic)}" : "")
    } else if (standing == "unknown") {
        tone = "p-message-info"; icon = "pi pi-info-circle"; iconColor = "hub-text-link"
        title = "Running ${esc(running)}"
        summary = "Latest public release not checked yet"
    } else {
        tone = "p-message-success"; icon = "pi pi-check-circle"; iconColor = "hub-text-success"
        title = "Up to date: running ${esc(running)}"
        summary = running == latestPublic ? "The latest public release" : "Newer than the latest public release, ${esc(latestPublic)}"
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

/** What the running action does and what to expect, under the banner that shows its progress. */
/**
 * While a switch or update runs, the page's own refresh fails once the hub goes down and leaves it blank.
 * This script does what the hub's /hub/rebooting page does: when the hub stops answering it covers the
 * page with a restart notice, polls "/" every 3 s, and returns to this app page once the hub answers.
 * The notice also goes up while the app's content is missing from the page, as it was when the page went
 * blank during a restart, and comes down if the content returns before the hub goes down. The watch keeps a timestamped log in localStorage (psRestartLog) for diagnosis.
 * It lives on window, so the page's refreshes (each runs the script again) don't start it twice, and it
 * ends once the app's page is back without the action.
 */
private String restartWatchHtml(Map op) {
    String js = '''
(function () {
  if (window.psRestartWatch) return;
  var w = window.psRestartWatch = { down: false, blank: false, back: location.pathname };
  // A timeline of the watch, kept in the browser across the return to the page, for diagnosis.
  function note(ev) {
    try {
      var l = JSON.parse(localStorage.getItem('psRestartLog') || '[]');
      l.push(new Date().toISOString() + ' ' + ev);
      localStorage.setItem('psRestartLog', JSON.stringify(l.slice(-60)));
    } catch (e) {}
  }
  function cover(why) {
    if (document.getElementById('ps-restart-cover')) return;
    note('cover: ' + why);
    var d = document.createElement('div');
    d.id = 'ps-restart-cover';
    d.style.cssText = 'position:fixed;inset:0;z-index:99999;display:flex;align-items:center;justify-content:center;' +
      'background:var(--surface-ground,#121212);color:var(--text-color,#eee);text-align:center;padding:2rem';
    d.innerHTML = '<div><h1 style="font-size:1.6rem;margin-bottom:1rem">Hubitat is restarting on TARGET</h1>' +
      '<p>This page comes back by itself when the hub answers again, usually within a few minutes.</p>' +
      '<p style="opacity:.7">If the hub does not come back, open the Diagnostic Tool at DIAG.</p></div>';
    document.body.appendChild(d);
  }
  function tick() {
    // An update the hub is applying: go to its restart page, as its own update page does.
    var m = document.querySelector('.ps-restart-watch');
    if (m && m.getAttribute('data-reboot-page') && !w.down) {
      note('update applying; to /hub/rebooting');
      clearInterval(w.timer);
      location.href = '/hub/rebooting?t=' + Date.now();
      return;
    }
    var page = !!document.querySelector('.ps-overview');
    if (!page && !w.blank) {
      w.blank = true; note('page content gone'); cover('page content gone');
      // Diagnosis: would the hub serve its own restart page now? Record what it answers.
      note('checking the restart page');
      w.blankAt = Date.now();
      fetch('/hub/rebootingStatus', { cache: 'no-store', signal: AbortSignal.timeout(3000) }).then(function (r) { return r.text(); })
        .then(function (x) {
          note('rebootingStatus: ' + String(x).slice(0, 40));
          // The hub says it is restarting (an update does; a tool switch does not): use its own restart page.
          if (String(x).trim() === 'true' && !w.down) {
            note('hub restarting; to /hub/rebooting');
            clearInterval(w.timer);
            location.href = '/hub/rebooting?t=' + Date.now();
          }
        }, function (e) { note('rebootingStatus failed: ' + (e && e.name)); });
      fetch('/hub/rebooting', { cache: 'no-store', signal: AbortSignal.timeout(3000) }).then(function (r) { return r.text().then(function (x) {
        var pg = /data-page="([^"]*)"/.exec(x);
        note('/hub/rebooting: HTTP ' + r.status + ', data-page=' + (pg ? pg[1] : '?') + ', reboot data ' + (x.indexOf('hub-reboot-data') >= 0 ? 'present' : 'absent'));
      }); }, function (e) { note('/hub/rebooting failed: ' + (e && e.name)); });
    }
    if (page && w.blank && !w.down) {
      w.blank = false; note('page content back');
      var cv = document.getElementById('ps-restart-cover'); if (cv) cv.remove();
    }
    var c = new AbortController();
    var t = setTimeout(function () { c.abort(); }, 3000);
    var t0 = Date.now();
    fetch(w.down ? '/' : '/hub/basicPing', { cache: 'no-store', signal: c.signal }).then(function (r) {
      clearTimeout(t);
      // A 503 is the hub's startup page: the hub is not back yet.
      if (!r.ok) throw { name: 'HTTP ' + r.status };
      if (w.down) { note('hub answered ' + r.status + ' after ' + (Date.now() - t0) + ' ms; back to the page'); location.href = w.back; return; }
      // The page content stayed away while the hub kept answering: reload the app page rather than
      // leave the notice up (seen on an update, where the hub never stopped answering the ping).
      if (!page && w.blank && Date.now() - w.blankAt > 60000) {
        note('page content gone 60 s with the hub answering; reloading the page');
        clearInterval(w.timer);
        location.href = w.back;
        return;
      }
      // Ends only once the app's page is back without the action.
      if (page && !document.querySelector('.ps-restart-watch')) {
        note('action over'); clearInterval(w.timer); delete window.psRestartWatch;
      }
    }).catch(function (e) {
      clearTimeout(t);
      if (!w.down) note('hub not answering (' + (e && e.name) + ' after ' + (Date.now() - t0) + ' ms)');
      w.down = true;
      cover('hub not answering');
    });
  }
  note('watch started for TARGET');
  w.timer = setInterval(tick, 3000);
})();
'''
    String ip = esc(location.hub.localIP as String)
    js = js.replace("TARGET", esc(op.target as String)).replace("DIAG", "http://${ip}:8081")
    return "<span class='ps-restart-watch'${op.applying ? " data-reboot-page='1'" : ''}></span><script>${js}</script>"
}

private String progressHtml(Map op) {
    String target = esc(op.target as String)
    String ip = location.hub.localIP
    String diag = "<a class='hub-text-link' href='http://${esc(ip)}:8081' target='_blank'>http://${esc(ip)}:8081</a>"
    List<String> lines = []
    switch (op.kind) {
        case "public":
        case "check":
            lines << "The hub's Diagnostic Tool is downloading the latest public release, if it is not stored yet."
            lines << (op.kind == "public" ? "When it is stored, the hub switches to it and restarts, as you confirmed." : "Nothing is switched; the build is only stored.")
            break
        case "line":
            lines << "The hub is downloading the latest ${target} build. Nothing is switched; the build is only stored."
            break
        case "beta":
            lines << "The hub downloads beta ${target}, unpacks it, then restarts on it. It is unreachable for a few minutes while it restarts."
            lines << "If the hub does not come back, open the Diagnostic Tool at ${diag}."
            break
        default:
            if (op.back) {
                lines << "The hub is back on ${target} and finishing its startup; the result shows here in a moment."
                break
            }
            lines << "The hub is restarting on ${target}. It is unreachable for a few minutes; reload this page if it stops refreshing."
            lines << "If the hub does not come back, open the Diagnostic Tool at ${diag}."
    }
    lines << "<span class='text-color-secondary'>You can leave this page; the result shows here when you come back.</span>"
    return lines.collect { "<div class='mb-1'>${it}</div>" }.join("")
}

private String resultHtml(Map r) {
    String cls = r.ok ? "hub-text-success" : "hub-text-danger"
    String icon = r.ok ? "pi pi-check" : "pi pi-exclamation-circle"
    String when = r.at ? new Date(r.at as long).format("HH:mm", location.timeZone) : ""
    return "<div class='${cls} mt-3'><i class='${icon} mr-2' aria-hidden='true'></i>${esc(r.text as String)}" +
        (when ? " <span class='text-color-secondary'>(${when})</span>" : "") + "</div>"
}

private String publicHtml(String running, String latestPublic, boolean lowSpace, boolean latestStored) {
    if (latestPublic && latestPublic == running) {
        String when = state.latestPublic?.at ? new Date(state.latestPublic.at as long).format("yyyy-MM-dd HH:mm", location.timeZone) : ""
        return "<div>This hub runs the latest public release, <b>${esc(running)}</b>. <span class='text-color-secondary'>Checked ${esc(when)}; " +
            "Check again asks the Diagnostic Tool whether a newer one is out, and stores it without switching.</span></div>"
    }
    String s = "<div class='text-color-secondary'>Install asks first, then downloads the latest public release through the hub's Diagnostic Tool if it is not stored, and switches to it; the switch can go to an older or a newer build than the running one. Download without switching only stores it and shows which build it is. Either way the hub stays in the beta program.</div>"
    if (latestPublic) {
        String when = state.latestPublic?.at ? new Date(state.latestPublic.at as long).format("yyyy-MM-dd HH:mm", location.timeZone) : ""
        s += "<div class='mt-2'>Latest public release: <b>${esc(latestPublic)}</b>${latestPublic == running ? ' (running)' : ''} <span class='text-color-secondary'>checked ${esc(when)}</span></div>"
        if (!latestStored) s += "<div class='mt-1'>It is not stored on this hub now; Install downloads it first.</div>"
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
    // The hub's list does not say which builds are betas; label only what the app can establish.
    String stable = state.stableVersion?.version as String
    String checked = state.latestPublic?.at ? new Date(state.latestPublic.at as long).format("yyyy-MM-dd HH:mm", location.timeZone) : ""
    String hint = ""
    if (ver == latestPublic) {
        tags << "<span class='hub-text-link font-semibold'>Latest public</span>"
    } else if (latestPublic && cmpVersion(ver, latestPublic) > 0) {
        tags << "<span class='hub-text-warning' title='Newer than the latest public release, ${esc(latestPublic)}, as checked ${esc(checked)}'>Beta</span>"
    } else if (ver == stable || ((state.publicBuilds ?: []) as List).contains(ver)) {
        tags << "<span class='text-color-secondary' title='${ver == stable ? 'The Diagnostic Tool lists it as the latest stable release' : 'The latest build of its line, as the Diagnostic Tool served it'}'>Public</span>"
    } else {
        hint = latestPublic ? "A beta or an earlier public release; the hub does not say which" :
            "Beta or public is not known until the latest public release has been checked"
    }
    if (v.protectionReason == ROLLBACK_REASON) tags << "<span class='hub-text-warning'>Protected (rollback)</span>"
    return "<div class='ps-row flex align-items-center gap-3 border-1 surface-border border-round px-3 py-2'>" +
        "<span class='font-semibold text-color'${hint ? " title='${esc(hint)}' style='cursor:help'" : ''}>${esc(ver)}</span>${tags.join(' &middot; ')}</div>"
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
    if (c.kind == "public") {
        what = "Download the latest public release${target ? " (<b>${esc(target)}</b> when last checked)" : ''} and switch this hub to it?"
        warnings << "The download takes 1 to 2 minutes and changes nothing; the switch and the restart follow on their own."
        lineChange = target && isLineDowngrade(running, target)
        if (lineChange) {
            warnings << "This leaves the ${esc(lineOf(running))} line for the older ${esc(lineOf(target))} line. " +
                "Apps and drivers that need a newer platform may stop working."
        }
    } else if (c.kind == "beta") {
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
        String verb = c.kind == "beta" ? "update" : c.kind == "public" ? "install" : "switch"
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
