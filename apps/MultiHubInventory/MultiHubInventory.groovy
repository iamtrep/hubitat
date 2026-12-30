/*
 * Multi-Hub Inventory — read-only cross-hub device aggregator.
 * Copyright (c) 2026 PJ. SPDX-License-Identifier: MIT
 */
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap
import java.nio.file.NoSuchFileException

@Field static final String CODE_VERSION = "0.10.2"
@Field static final String UI_FILE = "multi_hub_inventory_ui.html"
@Field static final String IMPORT_URL_APP = "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/MultiHubInventory/MultiHubInventory.groovy"
@Field static final String IMPORT_URL_WEB = "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/MultiHubInventory/multi_hub_inventory_ui.html"
// updateSelfFromUrl() first appears in this build; older hubs keep the Apps Code Import link.
@Field static final String SELF_UPDATE_MIN_FW = "2.5.3.103"
@Field static volatile String uiVersionCache = null
// Peer probe results, keyed "${app.id}:${pid}" -> [baseUrl, reachable]. Kept out of state.peerList so
// probe callbacks never rewrite the list initialize() owns. In memory only: the result is transient
// and re-probed by initialize(); after a reboot the config page triggers a fresh probe.
@Field static final ConcurrentHashMap<String, Map> peerReachability = new ConcurrentHashMap<>()
// Decrypted peer tokens, kept in memory only (shared/secret-store-app.groovy)
@Field static final ConcurrentHashMap<String, List<String>> SECRET_CACHE = new ConcurrentHashMap<>()
// Green badge appended to the app label (visible in the Apps list) when a newer release is
// published on GitHub. UPDATE_BADGE_RE strips any prior badge so re-applying is idempotent and
// survives the label being saved verbatim through the "Assign a name" input on Done.
@Field static final String UPDATE_AVAILABLE_BADGE = ' <span style="color:var(--hubitat-success-color, #356700); font-weight:bold;">update available</span>'
@Field static final java.util.regex.Pattern UPDATE_BADGE_RE = ~/(?i)\s*<span\b[^>]*>\s*update available\s*<\/span>\s*$/

definition(
    name: "Multi-Hub Inventory",
    namespace: "iamtrep",
    author: "pj",
    description: "Read-only cross-hub device inventory, aggregated from each hub's Hub Inspector audit API",
    menu: "Apps",
    category: "Utility",
    singleInstance: true,
    importUrl: IMPORT_URL_APP,
    documentationLink: "https://github.com/iamtrep/hubitat/tree/main/apps/MultiHubInventory",
    oauth: true,
    iconUrl: "", iconX2Url: "", iconX3Url: ""
)

preferences { page(name: "mainPage") }

mappings {
    path('/ui.html')   { action: [GET: 'serveUI'] }
    path('/api/peers') { action: [GET: 'apiPeers'] }
    path('/api/peer')  { action: [GET: 'apiPeer'] }
    path('/api/reinit') { action: [POST: 'apiReinit'] }
    path('/api/version/check') { action: [GET: 'apiVersionCheck'] }
    path('/api/version/update') { action: [POST: 'apiSelfUpdate'] }
    path('/api/ui/sync')       { action: [POST: 'apiSyncUI'] }
}

// ===== CONFIG PAGE =====
Map mainPage() {
    if (state.peerIds == null) state.peerIds = [1]
    capturePeerTokens()
    reprobeIfNoResults()
    dynamicPage(name: "mainPage", title: "Multi-Hub Inventory v${CODE_VERSION}", install: true, uninstall: true) {
        section("Hubs") {
            paragraph "For each hub running Hub Inspector, paste its API base URL with the access token, e.g.<br><code>http://192.168.0.10/apps/api/247/api/?access_token=abcd…</code><br>(the <code>/api/</code> path, not the <code>ui.html</code> link). Include this hub as a peer too, pointing at its own Hub Inspector. On save, the token moves into encrypted storage and leaves the field; paste a full URL again to change it."
            (state.peerIds as List).each { Integer p ->
                input "peer_${p}_label", "text", title: "Hub ${p} label",   required: false, width: 4
                input "peer_${p}_url",   "text", title: "Hub ${p} API URL", required: false, width: 6, submitOnChange: true
                input "btnRemoveHub_${p}", "button", title: "Remove ${p}", width: 2
                Map pinfo = (state.peerList ?: []).find { (it as Map).pid == p } as Map
                String st = pinfo ? peerReachable(pinfo) : null
                if (st) {
                    String icon = (st == 'ok') ? '✅' : (st == 'auth') ? '🔒 auth failed' : (st == 'unreachable') ? '⚠️ unreachable' : "⚠️ ${st}"
                    paragraph "&nbsp;&nbsp;↳ ${icon}${pinfo?.self ? ' · this hub (loopback)' : ''}", width: 12
                }
            }
            input "btnAddHub", "button", title: "➕ Add hub"
        }
        section("Dashboard") {
            if (state.accessToken) {
                href url: "${fullLocalApiServerUrl}/ui.html?access_token=${state.accessToken}",
                     title: "Open Multi-Hub Inventory", style: "external", required: false
                tokenResetInputs()
            } else {
                String ep0 = getAppEditorPath()
                String codeLink0 = ep0 ? "<a href='${ep0}' target='_blank'>Apps Code</a>" : "Apps Code"
                paragraph "Enable OAuth (${codeLink0} → this app → OAuth) and re-open to get the dashboard link."
            }
        }
        section {
            String uiVer = getUIVersion()
            String latest = checkGithubVersion()
            if (uiVer != "Unknown" && uiVer != CODE_VERSION) {
                paragraph "⚠️ <b>Version mismatch:</b> dashboard HTML is v${uiVer} but the app is v${CODE_VERSION}. It auto-syncs from GitHub on save; if this persists, re-open the app or upload the HTML to File Manager manually."
            } else {
                paragraph "<small>App v${CODE_VERSION} · Dashboard UI v${uiVer}</small>"
            }
            if (state.selfUpdateError) {
                paragraph "⚠️ <b>Update failed:</b> ${state.selfUpdateError}"
                state.remove('selfUpdateError')
            }
            if (isNewer(latest, CODE_VERSION)) {
                String ep = getAppEditorPath()
                String codeLink = ep ? "<a href='${ep}' target='_blank'>Apps Code</a>" : "Apps Code"
                String importLink = selfUpdateSupported() ? "Click <b>Update now</b> below, or use Import in ${codeLink}." : "Use Import in ${codeLink} to update."
                paragraph "🔄 <b>Update available:</b> v${latest} on GitHub (you have v${CODE_VERSION}). ${importLink}"
                if (selfUpdateSupported()) input "btnSelfUpdate", "button", title: "Update now"
            }
        }
        section("Logging") {
            input name: "encryptSecrets", type: "bool", title: "Store the peer tokens encrypted", description: encryptSecretsHelp(), defaultValue: true
            input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (debugEnable) {
                input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
            }
        }
    }
}

// Parse a Hub Inspector API base URL + access token, accepting BOTH shapes:
//   local: http://<ip>/apps/api/<id>/api/?access_token=<tok>
//   cloud: https://cloud.hubitat.com/api/<cloudHubId>/apps/<id>/api/?access_token=<tok>
// Capture everything up to the LAST "/api" segment before the query as the base (the proxy
// appends /audit/... to it), then the token. Greedy [^?\s]+/api lands on the app's /api base
// in either shape (the cloud URL also has an earlier /api/<cloudHubId> which is correctly skipped).
// The token is null for a URL whose token was already moved into state (tokenName).
private Map parsePeerUrl(String raw) {
    java.util.regex.Matcher m = (raw =~ /(https?:\/\/[^?\s]+\/api)\/?(?:\?.*?access_token=([a-fA-F0-9\-]+))?/)
    if (m.find()) return [baseUrl: m.group(1).replaceAll(/\/+$/, ''), token: m.group(2)]
    return null
}

// The URL field submits on change, so a pasted token is moved into state on the next page render
// instead of waiting in the setting until Done.
private void capturePeerTokens() {
    (state.peerIds ?: []).each { Integer p ->
        String raw = settings["peer_${p}_url"] as String
        Map parsed = raw ? parsePeerUrl(raw) : null
        if (parsed?.token) {
            writeSecret(tokenName(p), parsed.token as String)
            app.updateSetting("peer_${p}_url", [type: "text", value: "${parsed.baseUrl}/".toString()])
        }
    }
}

// A peer's token in state: peerToken<pid>Enc, or peerToken<pid> with encryptSecrets off
private static String tokenName(Object pid) {
    return "peerToken${pid}".toString()
}

// 0.9.2 and earlier kept the ciphertexts in one map, state.peerTokens, by pid
private void migratePeerTokens() {
    Map old = (state.peerTokens ?: [:]) as Map
    old.each { k, enc -> if (enc) state["${tokenName(k)}Enc".toString()] = enc }
    state.remove("peerTokens")
}

// Peer tokens are kept encrypted with the hub's key unless encryptSecrets is off, so the app's
// settings and state pages don't show them. A hub migration loses the key: turn encryption off
// before one, or paste each peer's full URL again after it.
private String peerToken(Map peer) {
    // An API call can come between a code update and the updated() it schedules
    if (state.peerTokens != null) migratePeerTokens()
    return readSecret(tokenName(peer.pid))
}

void appButtonHandler(String btn) {
    checkVersion()
    if (tokenResetButton(btn)) return
    if (btn == 'btnSelfUpdate') {
        Map r = selfUpdate()
        if (!r.success) state.selfUpdateError = r.error
        return
    }
    List ids = (state.peerIds ?: []) as List
    if (btn == 'btnAddHub') {
        Integer next = ids ? ((ids.max() as Integer) + 1) : 1
        ids << next; state.peerIds = ids
    } else if (btn?.startsWith('btnRemoveHub_')) {
        Integer p = btn.replace('btnRemoveHub_', '') as Integer
        ids.remove((Object) p); state.peerIds = ids
        app.removeSetting("peer_${p}_label"); app.removeSetting("peer_${p}_url")
        writeSecret(tokenName(p), null)
    }
}

// ===== LIFECYCLE =====
void installed() { state.peerIds = [1]; checkOAuth(); runIn(1, 'syncUIForced'); initialize() }
void uninstalled() {
    forgetSecrets()
}
void updated()   { uiVersionCache = null; runIn(1, 'syncUIForced'); initialize() }
// True when webBase (scheme://host[:port]) names hubIp exactly. A substring test would take
// 192.168.1.80 for hub 192.168.1.8 and route the peer's calls to this hub with the peer's token.
static boolean isSelfHost(String webBase, String hubIp) {
    if (!hubIp || !webBase) return false
    String host = webBase.replaceFirst(/^https?:\/\//, '').replaceFirst(/[:\/].*$/, '')
    return host == hubIp
}
void initialize() {
    checkVersion(false)
    if (!state.accessToken) checkOAuth()
    String hubIp = location?.hubs ? location.hubs[0]?.localIP : null
    List peerList = []
    migratePeerTokens()
    storeSecrets((state.peerIds ?: []).collectEntries { [(tokenName(it)): null] } as Map<String, String>)
    (state.peerIds ?: []).each { Integer p ->
        String raw = settings["peer_${p}_url"] as String
        if (!raw) return
        Map parsed = parsePeerUrl(raw)
        if (!parsed) {
            // Drop the query so a token pasted with an unparseable URL doesn't stay in the setting.
            int q = raw.indexOf('?')
            if (q >= 0) app.updateSetting("peer_${p}_url", [type: "text", value: raw.substring(0, q)])
            logWarn "peer ${p}: could not parse URL; paste the Hub Inspector API URL again"
            return
        }
        if (parsed.token) {
            writeSecret(tokenName(p), parsed.token as String)
            app.updateSetting("peer_${p}_url", [type: "text", value: "${parsed.baseUrl}/".toString()])
        } else if (!hasSecret(tokenName(p))) {
            logWarn "peer ${p}: no access token; paste its full URL"
            return
        }
        String label = (settings["peer_${p}_label"] as String) ?: parsed.baseUrl
        // webBase: scheme+host of the peer (everything before /apps/) — used for browser device links.
        String webBase = (parsed.baseUrl =~ /^(https?:\/\/[^\/]+)/)[0][1] ?: ''
        // Self-peer: a hub can't HTTP its own external IP, so route this app's server-side calls
        // through the loopback while keeping webBase = real IP (browser device links resolve to it).
        // A loopback URL is this hub too; give the browser its LAN address so device links and
        // Hub Mesh source matching (remote URLs carry the LAN IP) resolve.
        if (hubIp && webBase ==~ /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?$/) webBase = "http://${hubIp}"
        boolean isSelf = isSelfHost(webBase, hubIp)
        String callBase = isSelf ? parsed.baseUrl.replaceFirst(/^https?:\/\/[^\/]+/, 'http://127.0.0.1:8080') : parsed.baseUrl
        if (isSelf) logCfg "peer ${p} is this hub — routing API calls via loopback"
        peerList << [pid: p, label: label, baseUrl: callBase, webBase: webBase, self: isSelf]
    }
    // Tokens of removed peers
    List<String> kept = (state.peerIds ?: []).collect { tokenName(it) }
    state.keySet().findAll { String k -> k ==~ /peerToken\d+(Enc)?/ && !kept.contains(k - ~/Enc$/) }.each { writeSecret((it as String) - ~/Enc$/, null) }
    state.peerList = peerList
    String keyPrefix = "${app.id}:"
    peerReachability.keySet().removeIf { String k -> k.startsWith(keyPrefix) }
    logCfg "Multi-Hub Inventory initialized with ${peerList.size()} peer(s)"
    // Keep the Apps-list "update available" badge current even when the config page is never opened:
    // poll GitHub daily for a newer release, and reconcile the label now so the badge clears
    // immediately after the user updates the installed code. (Same-handler reschedule is idempotent.)
    schedule("0 41 3 * * ?", "scheduledVersionCheck")
    refreshUpdateLabel()
    if (peerList) runIn(2, 'probePeers')
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
}

private void checkVersion(boolean reinit = true) {
    if (state.version == CODE_VERSION) return
    if (!reinit) {
        logVer "New version: ${CODE_VERSION} (was: ${state.version})"
        state.version = CODE_VERSION
        state.remove("reinitArmedAt")
        return
    }
    // The version is recorded by initialize(), so a lost re-init job is scheduled again by a later event.
    if (now() - ((state.reinitArmedAt ?: 0L) as long) < 60000L) return
    state.reinitArmedAt = now()
    runIn(1, "updated", [misfire: "ignore"])
}

void logsOff() {
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "Debug/trace logging auto-disabled"
}

// Creates the access token, turning OAuth on first when the token can't be created yet.
private boolean checkOAuth() {
    if (state.accessToken) return true
    try {
        createAccessToken()
        return state.accessToken != null
    } catch (Exception e) {
        logDebug "OAuth is not enabled yet, turning it on"
        if (!autoEnableOAuth()) return false
        try {
            createAccessToken()
            return state.accessToken != null
        } catch (Exception e2) {
            logError "OAuth is on but token creation failed: ${e2.message}"
            return false
        }
    }
}

private String getAppTypeId() {
    return app.getAppTypeId()?.toString()
}

private String getAppEditorPath() {
    String typeId = getAppTypeId()
    return typeId ? "/app/editor/${typeId}" : null
}

// Turns OAuth on for this app type through the hub's loopback API, which needs no login.
// The save needs the code's current version number, read first.
private boolean autoEnableOAuth() {
    String base = "http://127.0.0.1:8080"
    String typeId = app.getAppTypeId()?.toString()
    if (!typeId) { logError "Could not find this app's type id"; return false }
    String internalVer = null
    try {
        httpGet([uri: base, path: "/app/ajax/code", query: [id: typeId], timeout: 15]) { resp ->
            internalVer = resp.data?.version?.toString()
        }
    } catch (Exception e) {
        logError "Could not read the app code version: ${e.message}"
        return false
    }
    if (!internalVer) { logError "Could not determine the app code version"; return false }
    boolean success = false
    try {
        httpPost([uri: base, path: "/app/edit/update", requestContentType: "application/x-www-form-urlencoded",
                  body: [id: typeId, version: internalVer, oauthEnabled: "true", _action_update: "Update"], timeout: 20]) { resp ->
            success = true
        }
    } catch (Exception e) {
        logError "Could not enable OAuth: ${e.message}"
    }
    return success
}

// Replaces the access token, so a leaked one stops working. Every URL that carries the old token
// fails from now on, or within a minute for a token in use (the endpoint filter caches an accepted
// token for 60 s). The log shows the last 4 characters of the new token only.
private boolean resetAccessToken() {
    try {
        revokeAccessToken()
    } catch (Exception e) {
        logDebug "No token to revoke: ${e.message}"
    }
    state.remove("accessToken")
    if (!checkOAuth()) {
        logError "Access token reset: no new token was created"
        return false
    }
    String t = state.accessToken as String
    logCfg "Access token reset, the new one ends …${t.substring(Math.max(0, t.length() - 4))}"
    return true
}

// The reset button for a page section that shows the app's URLs. A page can't show a dialog, so
// the first press shows a warning with the confirm and cancel buttons in its place.
private void tokenResetInputs() {
    if (state.tokenResetAsked) {
        paragraph "<b>Reset the access token?</b> The local and cloud URLs of this app change. " +
            "Every open page, bookmark and client that uses them stops working until it is given a new URL from this page."
        input "btnTokenResetYes", "button", title: "Yes, reset", width: 3
        input "btnTokenResetNo", "button", title: "Cancel", width: 3
    } else {
        input "btnTokenReset", "button", title: "Reset access token"
    }
}

// Handles the buttons of tokenResetInputs(); returns true when the button was one of them.
private boolean tokenResetButton(String btn) {
    if (btn == "btnTokenReset") {
        state.tokenResetAsked = true
    } else if (btn == "btnTokenResetNo") {
        state.remove("tokenResetAsked")
    } else if (btn == "btnTokenResetYes") {
        state.remove("tokenResetAsked")
        resetAccessToken()
    } else {
        return false
    }
    return true
}
private Map jsonResponse(def data, int status = 200) { return render(status: status, contentType: 'application/json', data: groovy.json.JsonOutput.toJson(data)) }

// ===== UPDATE MANAGEMENT =====
// Self-healing SPA: on install/update (and on File Manager loss), download the matching
// multi_hub_inventory_ui.html from GitHub and store it in File Manager — so the dashboard HTML
// never has to be uploaded by hand and can't silently drift behind the app version.
void syncUIForced() { checkVersion(); syncUI(true) }

void syncUI(boolean force = false) {
    if (!force && state.lastInstalledUIVersion == CODE_VERSION && (now() - (state.lastUISyncCheck ?: 0) < 86400000)) return
    logInfo "Syncing dashboard UI from GitHub (async)..."
    asynchttpGet('syncUICallback', [uri: IMPORT_URL_WEB, contentType: "text/plain", timeout: 30])
}

void syncUICallback(resp, data) {
    if (resp.hasError() || resp.status != 200) { logWarn "UI sync failed: HTTP ${resp.status}"; return }
    processSyncUIResponse(resp.data ?: "")
}

// Blocking sync — only for emergency recovery from serveUI when the File Manager copy is missing.
private boolean syncUIBlocking() {
    try {
        String html = null
        httpGet([uri: IMPORT_URL_WEB, contentType: "text/plain", timeout: 30]) { resp ->
            if (resp.success && resp.data) html = resp.data.text ?: resp.data.toString()
        }
        return processSyncUIResponse(html ?: "")
    } catch (Exception e) {
        logWarn "Failed to sync UI from GitHub: ${e.message}"
        return false
    }
}

// Validate the download (right app + HTML CODE_VERSION matches this app's) before storing it. The
// version gate is the lockstep guard: a GitHub UI whose CODE_VERSION mismatches the app is refused,
// so File Manager never holds a SPA that mismatches the installed app.
private boolean processSyncUIResponse(String html) {
    if (!html || !html.contains("Multi-Hub Inventory")) { logWarn "UI sync: downloaded content looks invalid"; return false }
    if (!html.contains("const CODE_VERSION = \"${CODE_VERSION}\"")) {
        logWarn "UI sync: GitHub UI version does not match app v${CODE_VERSION} — not storing"
        return false
    }
    uploadHubFile(UI_FILE, html.getBytes("UTF-8"))
    state.lastInstalledUIVersion = CODE_VERSION
    state.lastUISyncCheck = now()
    uiVersionCache = CODE_VERSION
    logVer "Dashboard UI synced from GitHub to v${CODE_VERSION}"
    return true
}

// CODE_VERSION embedded in the File Manager copy — for display + drift detection on the config page.
private String getUIVersion() {
    if (uiVersionCache) return uiVersionCache
    try {
        byte[] bytes = downloadHubFile(UI_FILE)
        if (bytes) {
            java.util.regex.Matcher m = (new String(bytes, 'UTF-8') =~ /const CODE_VERSION = "([^"]+)"/)
            if (m.find()) { uiVersionCache = m.group(1); return uiVersionCache }
        }
    } catch (Exception e) { logDebug "Error reading UI version: ${e.message}" }
    return "Unknown"
}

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

// Reflect GitHub update status in the app label so the Apps list shows a green "update available"
// badge without opening the app. Idempotent: strips any prior badge before deciding whether to
// re-append, so it never stacks and clears itself once the installed code catches up to GitHub.
private void refreshUpdateLabel() {
    try {
        String current = (app.getLabel() ?: "") as String
        String base = stripUpdateBadge(current)
        String remote = state.lastGithubVersion as String
        boolean outdated = remote && isNewer(remote, CODE_VERSION)
        String desired = outdated ? (base + UPDATE_AVAILABLE_BADGE) : base
        if (current != desired) {
            app.updateLabel(desired)
            logDebug "App label ${outdated ? "badged 'update available' (remote v${remote})" : 'badge cleared'}"
        }
    } catch (Exception e) {
        logDebug "refreshUpdateLabel error: ${e.message}"
    }
}

private String stripUpdateBadge(String label) {
    return label ? UPDATE_BADGE_RE.matcher(label).replaceAll('') : label
}

void scheduledVersionCheck() {
    checkVersion()
    logSched "Running scheduled GitHub version check"
    checkGithubVersion()   // stale-while-revalidate; the async callback refreshes the label
    refreshUpdateLabel()   // also reconcile the label against the already-cached version
}

// True if dotted-numeric version a is strictly newer than b (so a GitHub copy that is BEHIND the
// installed app never shows as an available update).
private boolean isNewer(String a, String b) {
    if (!a || !b) return false
    List pa = a.tokenize('.').collect { it.isInteger() ? it.toInteger() : 0 }
    List pb = b.tokenize('.').collect { it.isInteger() ? it.toInteger() : 0 }
    for (int i = 0; i < Math.max(pa.size(), pb.size()); i++) {
        int x = i < pa.size() ? (pa[i] as int) : 0
        int y = i < pb.size() ? (pb[i] as int) : 0
        if (x != y) return x > y
    }
    return false
}

// ===== REACHABILITY =====
// Peer auth goes in the Authorization header rather than ?access_token=, so the
// token stays out of the peer hub's access log. The platform's scheme match is
// case-sensitive: it must be exactly "Bearer".
private Map bearer(String token) {
    return ['Authorization': "Bearer ${token}".toString()]
}

// Probe each peer's audit/status (runIn'd off initialize) so the config page shows ok / auth /
// unreachable per hub before a scan is ever run. One probe at a time: each callback starts the next.
void probePeers() {
    checkVersion()
    probePeer(0)
}

private void probePeer(int i) {
    List peers = (state.peerList ?: []) as List
    if (i >= peers.size()) return
    Map peer = peers[i] as Map
    try {
        asynchttpGet('probePeerCallback', [uri: "${peer.baseUrl}/audit/status", headers: bearer(peerToken(peer)), contentType: 'application/json', timeout: 8], [i: i, pid: peer.pid, baseUrl: peer.baseUrl])
    } catch (Exception e) {
        logNet "Peer probe ${peer.label} failed: ${e.message}"
        setPeerReachable(peer, 'unreachable')
        probePeer(i + 1)
    }
}

void probePeerCallback(resp, data) {
    int i = data.i as int
    int status = resp.getStatus()
    String reachable
    if (resp.hasError()) {
        logNet "Peer probe ${data.baseUrl} failed: HTTP ${status}: ${resp.getErrorMessage()}"
        reachable = (status == 401 || status == 403) ? 'auth' : 'unreachable'
    } else {
        reachable = (status == 200) ? 'ok' : "http ${status}"
    }
    setPeerReachable([pid: data.pid, baseUrl: data.baseUrl], reachable)
    probePeer(i + 1)
}

private String reachabilityKey(Map peer) { "${app.id}:${peer.pid}".toString() }

private void setPeerReachable(Map peer, String reachable) {
    peerReachability.put(reachabilityKey(peer), [baseUrl: peer.baseUrl as String, reachable: reachable])
}

// The stored baseUrl guards against a result from a probe started before initialize() changed the peer's URL.
private String peerReachable(Map peer) {
    Map r = peerReachability.get(reachabilityKey(peer))
    return (r && r.baseUrl == peer.baseUrl) ? r.reachable as String : null
}

private void reprobeIfNoResults() {
    List peers = (state.peerList ?: []) as List
    if (peers && !peers.any { peerReachable(it as Map) }) runIn(2, 'probePeers')
}

// ===== API =====
// POST /api/reinit — re-run the lifecycle as if the user had clicked Done (re-syncs the UI, re-probes
// peers, arms the version-check cron, refreshes the update-label badge). A code push alone does NOT
// fire updated()/initialize(), so the deploy chain calls this after pushing new code.
Map apiReinit() {
    checkVersion()
    if (!checkOAuth()) return render(status: 403, contentType: 'text/plain', data: 'OAuth not enabled')
    logCfg "Reinitialize requested via API (running updated())"
    updated()
    return jsonResponse([success: true, version: CODE_VERSION])
}

// GET /api/version/check — current vs. latest GitHub version, for the SPA update badge.
Map apiVersionCheck() {
    checkVersion()
    if (!checkOAuth()) return render(status: 403, contentType: 'text/plain', data: 'OAuth not enabled')
    String latest = checkGithubVersion()
    if (!latest) return jsonResponse([error: "Unable to check for updates"])
    return jsonResponse([
        currentVersion: CODE_VERSION,
        latestVersion: latest,
        updateAvailable: isNewer(latest, CODE_VERSION),
        editorPath: getAppEditorPath(),
        selfUpdate: selfUpdateSupported()
    ])
}

// POST /api/version/update — replace the app code with the GitHub copy.
Map apiSelfUpdate() {
    checkVersion()
    if (!checkOAuth()) return render(status: 403, contentType: 'text/plain', data: 'OAuth not enabled')
    return jsonResponse(selfUpdate())
}

private boolean selfUpdateSupported() {
    String fw = location.hubs ? (location.hubs[0].firmwareVersionString ?: '') : ''
    return fw && !isNewer(SELF_UPDATE_MIN_FW, fw)
}

// The hub refuses (returns false) a source that fails to compile or carries another definition
// name or namespace. This invocation finishes on the old code and the platform runs neither
// updated() nor installed(), so schedule updated(): it runs the new code and syncs the matching UI.
private Map selfUpdate() {
    if (!selfUpdateSupported()) return [success: false, error: "Updating from the app needs hub firmware ${SELF_UPDATE_MIN_FW} or later."]
    boolean ok
    try {
        ok = updateSelfFromUrl(IMPORT_URL_APP) as boolean
    } catch (Exception e) {
        logError "Self-update from ${IMPORT_URL_APP} failed: ${e.message}"
        return [success: false, error: "Update failed: ${e.message}. Use Import on the Apps Code page instead."]
    }
    if (!ok) {
        logWarn "Hub refused the update from ${IMPORT_URL_APP}"
        return [success: false, error: "The hub refused the update. Use Import on the Apps Code page instead."]
    }
    logInfo "App code replaced from GitHub (was v${CODE_VERSION}); re-initializing"
    runIn(2, 'updated')
    return [success: true, previousVersion: CODE_VERSION]
}

// POST /api/ui/sync — manual re-download of the UI HTML from GitHub, for the SPA's Check-for-updates button.
Map apiSyncUI() {
    checkVersion()
    if (!checkOAuth()) return render(status: 403, contentType: 'text/plain', data: 'OAuth not enabled')
    logInfo "Manual UI sync requested via API..."
    boolean success = syncUIBlocking()
    return jsonResponse([success: success, version: CODE_VERSION])
}

// GET /api/peers — labels + pid + reachability. NEVER returns tokens.
Map apiPeers() {
    checkVersion()
    if (!checkOAuth()) return render(status: 403, contentType: 'text/plain', data: 'OAuth not enabled')
    List out = []
    (state.peerList ?: []).each { Map p -> out << [pid: p.pid, label: p.label, reachable: peerReachable(p), webBase: p.webBase ?: ''] }
    return jsonResponse([peers: out])
}

// GET /api/peer?hub=<pid>&op=start|status|data[&scanId=...] — same-origin forwarder.
// op is whitelisted; the caller passes a peer's stable pid (not its list position, which shifts when Done compacts the list), never a URL or token.
Map apiPeer() {
    checkVersion()
    if (!checkOAuth()) return render(status: 403, contentType: 'text/plain', data: 'OAuth not enabled')
    String op = (params.op ?: '') as String
    if (!(op in ['start', 'status', 'data'])) return jsonResponse([error: "invalid op"], 400)
    List peers = (state.peerList ?: []) as List
    String hubParam = (params.hub ?: '') as String
    Integer pid = hubParam.isInteger() ? hubParam.toInteger() : null
    Map peer = pid == null ? null : (peers.find { (it as Map).pid == pid } as Map)
    if (peer == null) return jsonResponse([error: "unknown hub"], 400)
    String base = peer.baseUrl, token = peerToken(peer)
    // Query via the query: map, not inline in the uri: 2.5.1.x drops an inline uri query
    // string (token/scanId are URL-safe, so the map carries them cleanly).
    String url; String method = 'GET'
    Map q = [:]
    if (op == 'start')       { url = "${base}/audit/start"; method = 'POST' }
    else if (op == 'status') { url = "${base}/audit/status"; String rawSid = params.scanId as String; if (rawSid && rawSid ==~ /[A-Za-z0-9_\-]+/) q.scanId = rawSid }
    else                     { url = "${base}/audit/data" }
    try {
        def body = null
        Closure handler = { resp -> body = resp.data }
        Map common = [uri: url, headers: bearer(token), contentType: 'application/json']
        if (q) common.query = q
        if (method == 'POST') httpPost(common + [requestContentType: 'application/json', timeout: 30], handler)
        else                  httpGet(common + [timeout: 90], handler)
        return jsonResponse(body ?: [:])
    } catch (groovyx.net.http.HttpResponseException e) {
        // Hub Inspector answers 404 when it has no scan in memory (cleared by a restart or update).
        Integer st = (e.response?.status ?: e.statusCode) as Integer
        // Non-2xx statuses so the SPA stops polling instead of retrying through the cloud relay.
        if (st == 404) return jsonResponse([error: "no scan"], 404)
        logWarn "peer ${idx} ${op} failed: HTTP ${st}"
        return jsonResponse([error: "HTTP ${st}".toString()], 502)
    } catch (Exception e) {
        String safeMsg = (e.message ?: '')?.replaceAll(/access_token=[^&\s]+/, 'access_token=REDACTED')
                                           ?.replaceAll(/Bearer\s+\S+/, 'Bearer REDACTED')
        logWarn "peer ${idx} ${op} failed: ${e.class?.simpleName}: ${safeMsg}"
        return jsonResponse([error: "peer call failed"], 502)
    }
}

// ===== UI SERVING =====
// Null when the file is missing: downloadHubFile throws up to 2.5.2 and returns null from 2.5.3.
private byte[] readUIFile() {
    try {
        return downloadHubFile(UI_FILE)
    } catch (NoSuchFileException ignored) {
        return null
    }
}

Map serveUI() {
    checkVersion()
    if (!checkOAuth()) return render(status: 403, contentType: 'text/plain', data: 'OAuth is not enabled for this app.')
    try {
        byte[] bytes = readUIFile()
        if (!bytes) {
            logError "${UI_FILE} missing from File Manager — attempting emergency sync from GitHub..."
            if (syncUIBlocking()) bytes = readUIFile()
        }
        if (!bytes) return render(status: 404, contentType: 'text/plain', data: "${UI_FILE} not found in File Manager. Re-open the app to auto-sync, or upload it manually.")
        String html = new String(bytes, 'UTF-8')
            .replace('${access_token}', state.accessToken)
            .replace('${api_base}', fullLocalApiServerUrl)
            .replace('${app_version}', CODE_VERSION)
        return render(status: 200, contentType: 'text/html', data: html)
    } catch (Exception e) {
        logError "serveUI: ${e.message}"
        return render(status: 500, contentType: 'text/plain', data: "Error serving UI: ${e.message}")
    }
}

// ── Logging (app) ─────────────────────────────────────────────────────
//   ⬇️ Evt  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${stripUpdateBadge(app.getLabel())}: " }

void logEvt  (String m) { if (debugEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${stripUpdateBadge(app.getLabel())}: ${m}" }
void logDebug(String m) { if (debugEnable) log.debug "${stripUpdateBadge(app.getLabel())}: ${m}" }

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
