// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 * Blink Manager — Parent Integration App
 *
 * Authenticates against the Blink cloud API (OAuth + PKCE + 2FA), discovers
 * cameras and networks, polls the homescreen endpoint, and dispatches state
 * to child Blink Network / Blink Camera drivers.
 *
 * Authentication flow follows the empirically-derived six-step sequence used
 * by the iOS app: authorize → signin (CSRF) → credentials → 2FA PIN →
 * authorize-for-code → token exchange. Refresh tokens persist in state and
 * a refresh is scheduled 5 minutes before expiry.
 */

import com.hubitat.app.ChildDeviceWrapper
import groovy.json.JsonOutput
import groovy.transform.CompileStatic
import groovy.transform.Field
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

definition(
    name: "Blink Manager",
    namespace: "iamtrep",
    author: "pj",
    description: "Blink camera integration with OAuth authentication and per-camera child drivers",
    menu: "Integrations",
    category: "Safety & Security",
    singleInstance: true,
    // Signing in creates the children and schedules before any Done, so the instance must count
    // as installed from the first open.
    installOnOpen: true,
    // Poll and token callbacks rewrite cloudStreak and notificationFlags. Only the user-driven
    // sign-in makes sync HTTP calls, so children wait on the parent only then.
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/integrations/Blink/BlinkManager.groovy",
    iconUrl: "",
    iconX2Url: ""
)

// --- Constants ---

@Field static final String CODE_VERSION = "1.2.1"

@Field static final String OAUTH_BASE_URL = "https://api.oauth.blink.com"
// The REST API host of a region ("tier"); {tier} is replaced. One constant, so a test build can point it elsewhere.
@Field static final String REST_URL_TEMPLATE = "https://rest-{tier}.immedia-semi.com"
@Field static final String CLIENT_ID = "ios"
@Field static final String APP_BRAND = "blink"
@Field static final String BLINK_CLIENT_APP_VERSION = "50.1"
@Field static final String SCOPE = "client"
@Field static final String REDIRECT_URI = "immedia-blink://applinks.blink.com/signin/callback"

// User agents match blinkpy's OAUTH_USER_AGENT / OAUTH_TOKEN_USER_AGENT.
@Field static final String UA_HTML = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.1 Mobile/15E148 Safari/604.1"
@Field static final String UA_TOKEN = "Blink/2511191620 CFNetwork/3860.200.71 Darwin/25.1.0"

@Field static final long TOKEN_REFRESH_BUFFER_MS = 300_000L

@Field static final String DNI_PREFIX_NETWORK = "blink-network-"
@Field static final String DNI_PREFIX_CAMERA = "blink-camera-"

@Field static final String DRIVER_NETWORK = "Blink Network"
@Field static final String DRIVER_CAMERA = "Blink Camera"

@Field static final int HTTP_TIMEOUT = 15
// Blink cloud failures (homescreen poll, token refresh) log at warn until this many
// in a row, then once at error, then at warn every OUTAGE_REMINDER_MS until they clear.
@Field static final int FAILURE_ERROR_THRESHOLD = 5
@Field static final long OUTAGE_REMINDER_MS = 3_600_000L
// Longest Retry-After honored, so a bad header can't stop polling for good.
@Field static final long RETRY_AFTER_MAX_MS = 3_600_000L
// A homescreen call sent less than this long after the last one is deferred, so a child refresh()
// or a command confirmation cannot multiply the polling rate. Below the 60 s poll interval, so a
// cron tick that fires a little early is never deferred.
@Field static final long HOMESCREEN_MIN_GAP_MS = 30_000L
// Token refreshes spent on homescreen 401s before the refreshed token itself counts as rejected.
@Field static final int HOMESCREEN_401_REFRESH_LIMIT = 1
@Field static final int DEBUG_LOG_TIMEOUT = 1800

// Decrypted tokens, kept in memory only (shared/secret-store-app.groovy)
@Field static final ConcurrentHashMap<String, List<String>> SECRET_CACHE = new ConcurrentHashMap<>()
// Login handshake (PKCE verifier, CSRF token, session cookies), kept in memory only from the
// credential POST to the token exchange, so state never holds a live login session. A reboot
// or code update while waiting for the PIN means starting the login again.
@Field static final ConcurrentHashMap<String, Map> LOGIN_SESSION = new ConcurrentHashMap<>()

private Map loginSession() {
    return LOGIN_SESSION.computeIfAbsent(app.id.toString()) { [:] }
}

// Clip-list lookback on first fetch — picks up clips that happened in the hour
// before the integration started, so a new install with recent activity isn't
// entirely silent. Subsequent fetches use the persisted cursor
// (atomicState.lastClipFetchTime), never further back than this.
@Field static final long CLIP_INITIAL_WINDOW_SEC = 3600L
// Each clip-list window starts this long before the cursor. A clip is listed only once it is
// uploaded but is stamped with its start, so one that was recording or uploading when the last request
// went out can fall before the cursor. Clips not newer than the camera's lastClipTime are skipped.
@Field static final long CLIP_OVERLAP_SEC = 300L
// Battery voltage is read from each battery camera's /config this often; a failed read is retried sooner.
@Field static final long BATTERY_CONFIG_INTERVAL_MS = 86_400_000L
@Field static final long BATTERY_CONFIG_RETRY_MS = 3_600_000L
// The USB storage status of a sync module is read this often, whether or not the last read worked.
@Field static final long USB_STATUS_INTERVAL_MS = 3_600_000L
// Camera status values already reported as unknown, so each is logged once per code load.
@Field static final Set<String> UNKNOWN_CAMERA_STATUS = ConcurrentHashMap.newKeySet()

preferences {
    page(name: "mainPage")
    page(name: "loginPage")
    page(name: "diagnosticsPage")
    page(name: "confirmDisconnectPage")
    page(name: "disconnectDonePage")
    page(name: "confirmResetPage")
    page(name: "resetDonePage")
    page(name: "confirmRemoveOrphansPage")
    page(name: "removeOrphansDonePage")
}

// --- Pages ---

Map mainPage() {
    dynamicPage(name: "mainPage", install: true, uninstall: true) {
        if (isAuthenticated()) {
            section("🟢 Status") {
                paragraph "Connected to Blink — region <b>${state.tier ?: '?'}</b>, account <b>${state.accountId ?: '?'}</b>"
                if (state.tokenExpiry) {
                    String exp = new Date((long) state.tokenExpiry).format("yyyy-MM-dd HH:mm", location.timeZone)
                    paragraph "<small>Token expires ${exp}.</small>"
                }
                if (atomicState.homescreenSummary) paragraph atomicState.homescreenSummary
            }
            section(hideable: true, hidden: false, "📷 Devices") {
                renderChildDeviceList()
                List<Map> orphans = (atomicState.orphanedDevices ?: []) as List<Map>
                if (orphans.size() > 0) {
                    paragraph "<span style='color:var(--hubitat-warning-color, #8a5a00)'><b>⚠️ Orphaned (${orphans.size()}):</b></span>"
                    orphans.each { Map o ->
                        paragraph "<a href='/device/edit/${o.id}' target='_blank'>${htmlEsc(o.label)}</a> <small>(${htmlEsc(o.dni)})</small>"
                    }
                    href "confirmRemoveOrphansPage", title: "Remove orphaned devices", description: "Asks for confirmation first"
                }
            }
            section("🛡️ Networks") {
                Map<String, String> known = (state.knownNetworks ?: [:]) as Map<String, String>
                if (known) {
                    input "managedNetworks", "enum", title: "Networks this hub manages (none selected = all)",
                        options: known, multiple: true, required: false, submitOnChange: true
                    paragraph "<small>Cameras follow their network. Devices of a network you take out show up under Orphaned on the next poll; remove them with the button there.</small>"
                } else {
                    paragraph "<small>The network list appears after the first poll.</small>"
                }
            }
            section("⏱️ Polling") {
                input "pollRate", "enum", title: "Poll interval (seconds)", options: ["60", "120", "300"], defaultValue: "60", submitOnChange: true
                input "btnRefreshNow", "button", title: "🔄 Refresh now"
            }
            section(hideable: true, hidden: true, "🔔 Blink notifications") {
                paragraph "<small>These mirror the notification toggles in the Blink mobile app. They are <b>account-wide</b> (not per-network or per-camera) and control whether Blink itself fires push notifications for events like low battery, camera offline, motion, etc. Toggle here and click <b>Done</b> at the top to save. See <a href='https://github.com/iamtrep/hubitat/tree/main/integrations/Blink#blink-notifications' target='_blank'>the README</a> for what each flag does — the exact set Blink exposes varies by account and changes over time.</small>"
                Map flags = (atomicState.notificationFlags ?: [:]) as Map
                if (flags.size() == 0) {
                    paragraph "<small><i>Not fetched yet — click the button below.</i></small>"
                } else {
                    flags.sort().each { String name, Object value ->
                        input "notif_${name}", "bool", title: humanizeFlag(name), defaultValue: (value as boolean), description: "<code>${name}</code>"
                    }
                }
                input "btnRefreshNotifications", "button", title: "🔄 Refresh notification flags"
            }
            section("🛠️ Diagnostics & advanced") {
                href "diagnosticsPage", title: "Open diagnostics", description: "Token state, manual re-fetch, disconnect, reset auth"
            }
        } else {
            section("🔴 Not connected") {
                paragraph "Connect your Blink account to get started."
                href "loginPage", title: "Login to Blink", description: "Enter your Blink credentials"
            }
        }
        section(hideable: true, hidden: true, "⚙️ Settings") {
            label title: "Assign a name", required: false
            input name: "encryptSecrets", type: "bool", title: "Store the Blink tokens encrypted", description: encryptSecretsHelp(), defaultValue: true
            input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (debugEnable) {
                input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
            }
        }
    }
}

// --- Diagnostics sub-page ---
//
// Houses the rare/destructive actions and raw state inspection so the main
// page stays focused on day-to-day use.

Map diagnosticsPage() {
    dynamicPage(name: "diagnosticsPage", title: "Blink Manager — Diagnostics", nextPage: "mainPage") {
        section("🩺 State snapshot") {
            String stored = secretsEncrypted() ? "set (encrypted)" : "set (not encrypted)"
            String at = hasSecret("accessToken") ? stored : "<i>null</i>"
            String rt = hasSecret("refreshToken") ? stored : "<i>null</i>"
            String exp = state.tokenExpiry ? new Date((long) state.tokenExpiry).format('HH:mm:ss', location.timeZone) : "<i>null</i>"
            paragraph rawHtml: true, """
                <b>isAuthenticated:</b> ${isAuthenticated()}<br>
                <b>accessToken:</b> ${at}<br>
                <b>refreshToken:</b> ${rt}<br>
                <b>tokenExpiry:</b> ${exp}<br>
                <b>tier:</b> ${state.tier ?: '<i>null</i>'} &nbsp; <b>accountId:</b> ${state.accountId ?: '<i>null</i>'}<br>
                <b>hardwareId:</b> <small>${state.hardwareId ?: '<i>null</i>'}</small><br>
                <b>needs2fa:</b> ${state.needs2fa ?: '<i>null</i>'}
            """.stripIndent()
        }
        if (!state.accountId) {
            section("Recovery") {
                paragraph "<span style='color:var(--hubitat-warning-color, #8a5a00)'><b>No account ID</b> — tier discovery failed.</span>"
                input "btnFetchTier", "button", title: "Re-fetch tier info"
            }
        }
        section("🚪 Disconnect / reset") {
            paragraph "<small>Use these only when something is wrong. <b>Disconnect</b> clears auth tokens but keeps tier/account info for one-click re-auth; <b>Reset</b> nukes everything and requires a full re-login.</small>"
            href "confirmDisconnectPage", title: "Disconnect", description: "Asks for confirmation first"
            href "confirmResetPage", title: "Reset auth state (full wipe)", description: "Asks for confirmation first"
        }
    }
}

// Escapes names and ids from the Blink account before they go into page HTML.
@CompileStatic
private static String htmlEsc(Object v) {
    if (v == null) return ""
    return v.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}

// snake_case Blink flag → "Snake case" — humanize the dynamic flag names Blink
// returns so users see "Low battery" rather than "low_battery" as the toggle label.
@CompileStatic
private static String humanizeFlag(String name) {
    if (!name) return ""
    String s = name.replace("_", " ").replace("-", " ").trim()
    if (s.length() == 0) return s
    return s.substring(0, 1).toUpperCase() + s.substring(1)
}

private void renderChildDeviceList() {
    List<ChildDeviceWrapper> kids = getChildDevices()
    if (kids.size() == 0) {
        paragraph "<small>No child devices yet — wait for the first poll or click <b>Refresh now</b>.</small>"
        return
    }
    List<ChildDeviceWrapper> networks = kids.findAll { it.deviceNetworkId?.startsWith(DNI_PREFIX_NETWORK) }
    List<ChildDeviceWrapper> cameras = kids.findAll { it.deviceNetworkId?.startsWith(DNI_PREFIX_CAMERA) }
    if (networks.size() > 0) {
        StringBuilder sb = new StringBuilder("<b>🛡️ Networks (${networks.size()})</b><br>")
        networks.each { ChildDeviceWrapper c ->
            sb.append("&nbsp;&nbsp;• <a href='/device/edit/${c.id}' target='_blank'>${htmlEsc(c.label ?: c.name)}</a><br>")
        }
        paragraph sb.toString()
    }
    if (cameras.size() > 0) {
        StringBuilder sb = new StringBuilder("<b>📹 Cameras (${cameras.size()})</b><br>")
        cameras.each { ChildDeviceWrapper c ->
            String typeTag = c.getDataValue("cameraType") ?: ""
            String typeSuffix = (typeTag && typeTag != "camera") ? " <small>(${htmlEsc(typeTag)})</small>" : ""
            sb.append("&nbsp;&nbsp;• <a href='/device/edit/${c.id}' target='_blank'>${htmlEsc(c.label ?: c.name)}</a>${typeSuffix}<br>")
        }
        paragraph sb.toString()
    }
}

Map loginPage() {
    dynamicPage(name: "loginPage", title: "Blink Login", nextPage: "mainPage") {
        if (state.authError) {
            section {
                paragraph "<span style='color:var(--hubitat-validation-color, #d32f2f);'><b>Error:</b> ${state.authError}</span>"
                state.remove("authError")
            }
        }
        if (isAuthenticated()) {
            section {
                paragraph "<b>✓ Connected to Blink.</b> Click <b>Next</b> to return to the main page."
            }
            return
        }
        if (state.needs2fa) {
            section("Two-Factor Authentication") {
                paragraph "A verification PIN has been sent to your device. Enter it below."
                input "blinkPin", "text", title: "Verification PIN", required: true, submitOnChange: true
                input "btnVerifyPin", "button", title: "Verify PIN"
                input "btnStartOver", "button", title: "Start over"
            }
        } else {
            section("Credentials") {
                input "blinkEmail", "text", title: "Email", required: true, submitOnChange: true
                input "blinkPassword", "password", title: "Password", required: true, submitOnChange: true
                input "btnLogin", "button", title: "Login"
            }
        }
    }
}

// --- Lifecycle ---

void installed() {
    logDebug "installed"
    state.version = CODE_VERSION
    initialize()
}

void updated() {
    logDebug "updated"
    unsubscribe()
    unschedule()
    if (debugEnable || traceEnable) runIn(DEBUG_LOG_TIMEOUT, "turnOffDebugLogging")
    initialize()
    pushNotificationFlagChanges()
}

void uninstalled() {
    logCfg "uninstalled"
    unschedule()
    forgetSecrets()
    LOGIN_SESSION.remove(app.id.toString())
    getChildDevices()?.each { ChildDeviceWrapper c ->
        try { deleteChildDevice(c.deviceNetworkId) } catch (Exception ignored) {}
    }
}

void initialize() {
    logDebug "initialize"
    checkVersion(false)
    // Also encrypts the plain tokens 1.1.1 and earlier stored
    storeSecrets([accessToken: null, refreshToken: null])
    subscribe(location, "systemStart", "systemStartHandler")
    if (!isAuthenticated()) {
        logSched "not authenticated yet, skipping schedules"
        return
    }
    if (state.tokenExpiry && now() >= ((long) state.tokenExpiry)) {
        logInfo "token expired, refreshing"
        refreshAccessToken()
    } else {
        scheduleTokenRefresh()
    }
    schedulePolling()
    runIn(2, "pollHomescreen")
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
    logInfo "systemStart: re-evaluating tokens + polling"
    if (!isAuthenticated()) return
    if (state.tokenExpiry && now() >= ((long) state.tokenExpiry)) {
        refreshAccessToken()
    } else {
        scheduleTokenRefresh()
    }
    schedulePolling()
    runIn(3, "pollHomescreen")
}

private void schedulePolling() {
    // 60 s is the lower bound per blinkpy's README ("API calls faster than 60 s
    // is not recommended as it can overwhelm Blink's servers"). Force-clamp in
    // case a user has a stale "30" value persisted from a prior release.
    int rate = Math.max(60, (pollRate ?: "60").toString().toInteger())
    Random rng = new Random()
    int offset = rng.nextInt(60)
    String cron
    if (rate == 60) {
        cron = "${offset} * * ? * *"
    } else {
        int minutes = rate.intdiv(60)
        cron = "${offset} */${minutes} * ? * *"
    }
    logSched "scheduling poll: ${cron}"
    schedule(cron, "pollHomescreen")
}

void turnOffDebugLogging() {
    logWarn "debug logging disabled"
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
}

// --- Confirmation pages ---
//
// Each destructive action is an href to a "done" page that performs it when rendered
// (idempotent: a re-render finds nothing left to do), reached from a confirm page that
// says what will happen and offers Cancel.

Map confirmDisconnectPage() {
    dynamicPage(name: "confirmDisconnectPage", title: "Disconnect from Blink?", nextPage: "mainPage") {
        section {
            paragraph "This clears the Blink auth tokens but keeps the region and account info, so you can sign in again with one click."
            href "disconnectDonePage", title: "Confirm: disconnect"
            href "diagnosticsPage", title: "Cancel — go back"
        }
    }
}

Map disconnectDonePage() {
    if (isAuthenticated()) logout()
    dynamicPage(name: "disconnectDonePage", title: "Disconnected", nextPage: "mainPage") {
        section {
            paragraph "Blink Manager is disconnected from Blink."
        }
    }
}

Map confirmResetPage() {
    dynamicPage(name: "confirmResetPage", title: "Reset auth state?", nextPage: "mainPage") {
        section {
            paragraph "This wipes all Blink auth, region and account state, and you will have to log in to Blink again from scratch."
            href "resetDonePage", title: "Confirm: full wipe"
            href "diagnosticsPage", title: "Cancel — go back"
        }
    }
}

Map resetDonePage() {
    clearAuthState()
    dynamicPage(name: "resetDonePage", title: "Auth state reset", nextPage: "mainPage") {
        section {
            paragraph "All Blink auth state has been cleared."
        }
    }
}

Map confirmRemoveOrphansPage() {
    int n = ((atomicState.orphanedDevices ?: []) as List).size()
    dynamicPage(name: "confirmRemoveOrphansPage", title: "Remove orphaned devices?", nextPage: "mainPage") {
        section {
            paragraph "This deletes ${n} Blink child device${n == 1 ? '' : 's'} that no longer belong to a selected network."
            if (n > 0) href "removeOrphansDonePage", title: "Confirm: remove ${n} device${n == 1 ? '' : 's'}"
            href "mainPage", title: "Cancel — go back"
        }
    }
}

Map removeOrphansDonePage() {
    int n = ((atomicState.orphanedDevices ?: []) as List).size()
    if (n > 0) removeOrphans()
    dynamicPage(name: "removeOrphansDonePage", title: "Orphans removed", nextPage: "mainPage") {
        section {
            paragraph n > 0 ? "Removed ${n} orphaned device${n == 1 ? '' : 's'}." : "No orphaned devices left to remove."
        }
    }
}

// --- Button Handler ---

void appButtonHandler(String btn) {
    checkVersion()
    logDebug "appButtonHandler: ${btn}"
    switch (btn) {
        case "btnLogin":          startOAuthFlow(); break
        case "btnVerifyPin":      verifyPin(); break
        case "btnStartOver":      cleanupEphemeralState(); break
        case "btnRefreshNow":            pollHomescreenNow(); break
        case "btnFetchTier":             fetchTierInfo(); break
        case "btnRefreshNotifications":  fetchNotificationFlags(); break
    }
}

private void removeOrphans() {
    List<Map> orphans = (atomicState.orphanedDevices ?: []) as List<Map>
    orphans.each { Map o ->
        String dni = o.dni as String
        logCfg "removing orphan: ${dni} (${o.label})"
        try { deleteChildDevice(dni) } catch (Exception e) { logError "delete ${dni}: ${e.message}" }
    }
    atomicState.orphanedDevices = []
    logCfg "removed ${orphans.size()} orphaned devices"
}

// --- OAuth: Steps 1-3 (CSRF + Credentials) ---

void startOAuthFlow() {
    logInfo "starting OAuth flow"

    if (!blinkEmail || !blinkPassword) {
        state.authError = "Email and password are required"
        return
    }

    Map pkce = generatePkce()
    LOGIN_SESSION.put(app.id.toString(), [codeVerifier: pkce.verifier, cookieJar: [:]])
    state.hardwareId = UUID.randomUUID().toString().toUpperCase()

    String authorizeUrl = buildAuthorizeUrl((String) pkce.challenge)
    logNet "step 1: GET authorize"
    httpGetNoRedirect(authorizeUrl, headersHtmlGet())
    logNet "step 1 cookies: ${loginSession().cookieJar?.keySet()}"

    logNet "step 2: GET signin"
    String csrfToken = null
    String step2Html = httpGetNoRedirect("${OAUTH_BASE_URL}/oauth/v2/signin", headersHtmlGetWithCookie())
    if (step2Html) {
        csrfToken = extractCsrfFromHtml(step2Html)
        logNet "step 2 CSRF from HTML: ${csrfToken ? 'found' : 'not found'}"
    }
    if (!csrfToken && loginSession().cookieJar?.containsKey("csrf-protection")) {
        csrfToken = ((Map) loginSession().cookieJar)["csrf-protection"] as String
        logNet "using csrf-protection cookie as CSRF token"
    }
    if (!csrfToken) {
        state.authError = "Failed to extract CSRF token"
        cleanupEphemeralState()
        return
    }
    loginSession().csrfToken = csrfToken

    logNet "step 3: POST credentials"
    String postBody = toQueryString([
        username    : blinkEmail,
        password    : blinkPassword,
        "csrf-token": csrfToken
    ])

    try {
        httpPost([
            uri        : "${OAUTH_BASE_URL}/oauth/v2/signin",
            headers    : headersHtmlPostWithCookie(),
            body       : postBody,
            textParser : true,
            timeout    : HTTP_TIMEOUT
        ]) { resp ->
            captureCookies(resp)
            logNet "step 3 status: ${resp.status}"
            if (resp.status == 412) {
                logInfo "2FA required (HTTP 412)"
                state.needs2fa = true
            } else {
                String location = getRedirectLocation(resp)
                String code = extractCodeFromUrl(location)
                if (!code) {
                    String body = readResponseBody(resp)
                    code = extractCodeFromUrl(body)
                    String newCsrf = extractCsrfFromHtml(body)
                    if (newCsrf) loginSession().csrfToken = newCsrf
                }
                if (code) {
                    logInfo "auth code received without 2FA"
                    exchangeCodeForTokens(code)
                    return
                }
                logInfo "assuming 2FA required"
                state.needs2fa = true
            }
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        logNet "step 3 exception: HTTP ${e.statusCode}"
        if (e.statusCode == 412) {
            logInfo "2FA required (HTTP 412)"
            state.needs2fa = true
            try { captureCookies(e.response) } catch (Exception ignored) {}
        } else {
            // Blink answers a wrong password with 401 and error_cause "invalid_user_credentials". The body is
            // only matched, never logged.
            String body = null
            try { body = readResponseBody(e.response) } catch (Exception ignored) {}
            boolean rejected = e.statusCode == 401 && body?.contains("invalid_user_credentials")
            logError "step 3 failed: HTTP ${e.statusCode}${rejected ? ' (credentials rejected)' : ''}"
            state.authError = rejected ? "Blink rejected the email or password" : "Login failed (HTTP ${e.statusCode})"
            cleanupEphemeralState()
            return
        }
    } catch (Exception e) {
        logError "step 3 failed: ${e.message}"
        state.authError = "Login failed: ${e.message}"
        cleanupEphemeralState()
        return
    }

    app.removeSetting("blinkPassword")
}

// --- OAuth: Steps 4-6 (PIN + Auth Code + Token Exchange) ---

void verifyPin() {
    logInfo "verifying 2FA PIN"
    if (!blinkPin) {
        state.authError = "PIN is required"
        return
    }

    // A hub reboot or code push drops the login session; no PIN can pass without it, so go back to the credentials form.
    if (!loginSession().csrfToken) {
        state.authError = "The login session was lost. Enter your credentials again."
        cleanupEphemeralState()
        return
    }
    String csrfToken = loginSession().csrfToken
    String postBody = toQueryString([
        "2fa_code"   : blinkPin,
        "csrf-token" : csrfToken,
        "remember_me": "false"
    ])
    // Removed before the request so a rejected or failed PIN doesn't stay in settings.
    app.removeSetting("blinkPin")

    boolean pinAccepted = false
    try {
        httpPost([
            uri        : "${OAUTH_BASE_URL}/oauth/v2/2fa/verify",
            headers    : headersHtmlPostWithCookie(),
            body       : postBody,
            textParser : true,
            timeout    : HTTP_TIMEOUT
        ]) { resp ->
            captureCookies(resp)
            logNet "step 4 status: ${resp.status}"
            String body = readResponseBody(resp)
            logTrace "step 4 response: ${body?.length() ?: 0} chars"
            if (resp.status == 200 || resp.status == 201 || body?.contains("auth-completed")) {
                pinAccepted = true
            }
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        if (e.statusCode == 201) {
            pinAccepted = true
            try { captureCookies(e.response) } catch (Exception ignored) {}
        } else if (e.statusCode in [400, 401, 403]) {
            state.authError = "Invalid PIN. Please try again."
            return
        } else {
            logError "step 4 failed: HTTP ${e.statusCode} ${e.message}"
            state.authError = "PIN verification failed (HTTP ${e.statusCode})"
            return
        }
    } catch (Exception e) {
        logError "step 4 failed: ${e.message}"
        state.authError = "PIN verification failed: ${e.message}"
        return
    }

    if (!pinAccepted) {
        state.authError = "PIN verification did not succeed. Please try again."
        return
    }

    app.removeSetting("blinkPin")
    runStep5()
}

void runStep5() {
    logNet "step 5: GET authorize (with session cookies)"
    String authorizeUrl = "${OAUTH_BASE_URL}/oauth/v2/authorize"
    String authCode = null

    try {
        httpGet([
            uri             : authorizeUrl,
            headers         : headersHtmlGetWithCookie(),
            textParser      : true,
            followRedirects : false,
            timeout         : HTTP_TIMEOUT
        ]) { resp ->
            captureCookies(resp)
            String location = getRedirectLocation(resp)
            logNet "step 5 Location: ${location?.replaceAll(/code=[^&]+/, "code=…")?.take(200)}"
            if (location) authCode = extractCodeFromUrl(location)
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        logNet "step 5 exception status: ${e.statusCode}"
        try {
            String locValue = getRedirectLocation(e.response)
            if (locValue) authCode = extractCodeFromUrl(locValue)
            captureCookies(e.response)
        } catch (Exception ignored) {}
    } catch (Exception e) {
        logNet "step 5 non-HTTP exception: ${e.message}, retrying with redirects"
        try {
            httpGet([
                uri        : authorizeUrl,
                headers    : headersHtmlGetWithCookie(),
                textParser : true,
                timeout    : HTTP_TIMEOUT
            ]) { resp ->
                captureCookies(resp)
                String location = getRedirectLocation(resp)
                if (location) authCode = extractCodeFromUrl(location)
            }
        } catch (Exception e2) {
            // Custom-scheme redirect (immedia-blink://) raises an error; extract code from message.
            authCode = extractCodeFromUrl(e2.message ?: "")
        }
    }

    if (!authCode) {
        state.authError = "Failed to obtain authorization code. Please try logging in again."
        cleanupEphemeralState()
        return
    }

    exchangeCodeForTokens(authCode)
}

void exchangeCodeForTokens(String code) {
    logNet "step 6: POST token exchange"

    String postBody = toQueryString([
        app_brand    : APP_BRAND,
        client_id    : CLIENT_ID,
        code         : code,
        code_verifier: loginSession().codeVerifier,
        grant_type   : "authorization_code",
        hardware_id  : state.hardwareId,
        redirect_uri : REDIRECT_URI,
        scope        : SCOPE
    ])

    try {
        httpPost([
            uri               : "${OAUTH_BASE_URL}/oauth/token",
            headers           : [
                "User-Agent": UA_TOKEN,
                "Accept"    : "application/json"
            ],
            body              : postBody,
            requestContentType: "application/x-www-form-urlencoded",
            contentType       : "application/json",
            timeout           : HTTP_TIMEOUT
        ]) { resp ->
            Map json = (resp.data instanceof String) ? (new groovy.json.JsonSlurper().parseText(resp.data as String) as Map) : (resp.data as Map)
            logTrace "token exchange response keys: ${json?.keySet()}"
            writeSecret("accessToken", json.access_token as String)
            writeSecret("refreshToken", json.refresh_token as String)
            long expiresIn = (json.expires_in ?: 3600L) as long
            state.tokenExpiry = now() + (expiresIn * 1000L)
            logInfo "token exchange OK, expires in ${expiresIn}s, accessToken: ${hasSecret("accessToken") ? 'set' : 'NULL'}"
            scheduleTokenRefresh()
            cleanupEphemeralState()
            fetchTierInfo(true, true)
            schedulePolling()
        }
    } catch (Exception e) {
        logError "token exchange failed: ${e.message}"
        state.authError = "Token exchange failed: ${e.message}"
        cleanupEphemeralState()
    }
}

// Sync, inside the execution that needs the token. Refresh tokens rotate: the request spends the old one, and under
// singleThreaded an async callback that waits more than 120 s (a hub restart's startup rush) is dropped, which would
// lose the new one and the sign-in with it. The flag also keeps two refreshes from running at once.
boolean refreshAccessToken() {
    checkVersion()
    logNet "refreshing access token"
    // Never sent empty: Blink would refuse it, and a refused refresh clears both tokens
    String refresh = readSecret("refreshToken")
    if (!refresh) {
        logError "no refresh token available"
        return false
    }

    String postBody = toQueryString([
        client_id    : CLIENT_ID,
        grant_type   : "refresh_token",
        hardware_id  : state.hardwareId ?: UUID.randomUUID().toString().toUpperCase(),
        refresh_token: refresh,
        scope        : SCOPE
    ])

    Map json = null
    try {
        httpPost([
            uri               : "${OAUTH_BASE_URL}/oauth/token",
            headers           : [
                "User-Agent": UA_TOKEN,
                "Accept"    : "application/json"
            ],
            body              : postBody,
            requestContentType: "application/x-www-form-urlencoded",
            contentType       : "application/json",
            timeout           : HTTP_TIMEOUT
        ]) { r ->
            if (r.status == 200) json = r.data as Map
            else logError "token refresh failed: HTTP ${r.status}"
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        int status = e.statusCode
        if (isTransientStatus(status)) {
            noteRetryAfterSeconds(e.response?.getFirstHeader("Retry-After")?.getValue() as String)
            noteCloudFailure("token refresh failed: HTTP ${status} ${e.message}")
            return false
        }
        logError "token refresh failed: HTTP ${status} ${e.message}${describeHttpBody(e.response)}"
        if (status == 401 || status == 400) {
            logWarn "refresh token rejected; tokens cleared (tier/accountId/hardwareId preserved for one-click re-auth)"
            clearTokensOnly()
            markChildrenOffline("signed out of Blink")
        }
        return false
    } catch (Exception e) {
        // No answer (timeout, unreachable): transient, the token is unchanged.
        noteCloudFailure("token refresh failed: ${e.message}")
        return false
    }
    if (json == null) return false
    try {
        writeSecret("accessToken", json.access_token as String)
        if (json.refresh_token) writeSecret("refreshToken", json.refresh_token as String)
        long expiresIn = (json.expires_in ?: 3600L) as long
        state.tokenExpiry = now() + (expiresIn * 1000L)
        logInfo "token refreshed, expires in ${expiresIn}s"
        scheduleTokenRefresh()
        return true
    } catch (Exception e) {
        logError "token refresh failed: ${e.message}"
        return false
    }
}

// The async refresh's callback, before 1.1.8: kept so a refresh in flight across the update is still stored.
void refreshTokenResponse(resp, data) {
    checkVersion()
    atomicState.remove("tokenRefreshSentAt")
    if (resp.hasError()) {
        int status = resp.getStatus()
        if (isTransientStatus(status)) {
            noteRetryAfter(resp)
            noteCloudFailure("token refresh failed: HTTP ${status} ${resp.getErrorMessage()}")
            return
        }
        logError "token refresh failed: HTTP ${status} ${resp.getErrorMessage()}${describeHttpBody(resp)}"
        if (status == 401 || status == 400) {
            logWarn "refresh token rejected; tokens cleared (tier/accountId/hardwareId preserved for one-click re-auth)"
            clearTokensOnly()
            markChildrenOffline("signed out of Blink")
        }
        return
    }
    if (resp.getStatus() != 200) {
        logError "token refresh failed: HTTP ${resp.getStatus()}"
        return
    }
    try {
        Map json = resp.json as Map
        writeSecret("accessToken", json.access_token as String)
        if (json.refresh_token) writeSecret("refreshToken", json.refresh_token as String)
        long expiresIn = (json.expires_in ?: 3600L) as long
        state.tokenExpiry = now() + (expiresIn * 1000L)
        logInfo "token refreshed, expires in ${expiresIn}s"
        scheduleTokenRefresh()
    } catch (Exception e) {
        logError "token refresh failed: ${e.message}"
    }
}

void scheduleTokenRefresh() {
    unschedule("refreshAccessToken")
    if (!state.tokenExpiry) return
    long refreshAt = ((long) state.tokenExpiry) - TOKEN_REFRESH_BUFFER_MS
    long delaySecs = Math.max(60L, (refreshAt - now()).intdiv(1000L))
    logSched "scheduling token refresh in ${delaySecs}s"
    runIn(delaySecs, "refreshAccessToken")
}

private void ensureValidToken() {
    if (!hasSecret("accessToken")) return
    if (state.tokenExpiry && now() >= (((long) state.tokenExpiry) - TOKEN_REFRESH_BUFFER_MS)) {
        logNet "token near expiry, refreshing inline"
        refreshAccessToken()
    }
}

// --- Tier & Account ---

void fetchTierInfo(boolean thenPoll = false, boolean thenFlags = false) {
    logNet "fetching tier info"
    String url = "${restBase("prod")}/api/v1/users/tier_info"
    // blinkpy's tier_info call shape: android UA + form-urlencoded Content-Type.
    Map headers = [
        "User-Agent"   : "27.0ANDROID_28373244",
        "Authorization": "Bearer ${readSecret("accessToken")}",
        "Accept"       : "application/json",
        "Content-Type" : "application/x-www-form-urlencoded"
    ]
    asynchttpGet("tierInfoResponse", [uri: url, headers: headers, timeout: HTTP_TIMEOUT], [thenPoll: thenPoll, thenFlags: thenFlags])
}

void tierInfoResponse(resp, data) {
    checkVersion()
    if (resp.hasError()) {
        logWarn "tier_info failed: HTTP ${resp.getStatus()} ${resp.getErrorMessage()}"
    } else if (resp.getStatus() != 200) {
        logWarn "tier_info failed: HTTP ${resp.getStatus()}"
    } else {
        try {
            Map json = resp.json as Map
            if (json.tier) state.tier = json.tier
            if (json.account_id) state.accountId = json.account_id
        } catch (Exception e) {
            logWarn "tier_info failed: ${e.message}"
        }
    }
    if (!state.tier) state.tier = "prod"
    logInfo "tier: ${state.tier}, accountId: ${state.accountId}"
    if (data?.thenPoll && state.accountId) pollHomescreen()
    if (data?.thenFlags) runIn(2, "fetchNotificationFlags")
}

// --- Polling & Discovery ---

// Entry for the schedule, child refresh() and command confirmations: a call inside the minimum gap
// is deferred to the end of it, and calls made meanwhile share that one pending run.
void pollHomescreen() {
    checkVersion()
    long wait = ((state.lastHomescreenPollAt ?: 0L) as long) + HOMESCREEN_MIN_GAP_MS - now()
    if (wait > 0L) {
        logSched "pollHomescreen: last poll ${wait} ms inside the minimum gap, deferred"
        runInMillis(wait + 250L, "pollHomescreen", [overwrite: true])
        return
    }
    pollHomescreenNow()
}

void pollHomescreenNow() {
    checkVersion()
    if (!isAuthenticated()) {
        logSched "pollHomescreen: not authenticated"
        return
    }
    if (!state.accountId) {
        logNet "pollHomescreen: no accountId, fetching tier info first"
        fetchTierInfo(true)
        return
    }
    if (now() < ((state.cloudPausedUntil ?: 0L) as long)) {
        logSched "pollHomescreen: Blink asked to retry later, skipped"
        return
    }
    ensureValidToken()

    String url = "${restBase(state.tier as String)}/api/v3/accounts/${state.accountId}/homescreen"
    logTrace "polling: ${url}"
    state.lastHomescreenPollAt = now()
    asynchttpGet("handleHomescreenResponse", [
        uri     : url,
        headers : bearerHeaders(),
        timeout : HTTP_TIMEOUT
    ])
}

// hasError() is true for every non-2xx status, so the 401 check comes first.
void handleHomescreenResponse(resp, data) {
    checkVersion()
    try {
        int status = resp.getStatus()
        if (status == 401) {
            int spent = (state.homescreen401Refreshes ?: 0) as int
            if (spent >= HOMESCREEN_401_REFRESH_LIMIT) {
                // The token just refreshed was refused too: more refreshes only spend the rotating refresh token.
                logError "homescreen 401 again after a token refresh; signing out, log in to Blink again"
                state.remove("homescreen401Refreshes")
                clearTokensOnly()
                markChildrenOffline("signed out of Blink")
                return
            }
            logWarn "homescreen 401, refreshing token and retrying"
            // A failed refresh is left to the next scheduled poll instead of a 3 s retry loop.
            if (refreshAccessToken()) {
                state.homescreen401Refreshes = spent + 1
                runIn(3, "pollHomescreenNow")
            }
            return
        }
        if (resp.hasError() || status != 200) {
            noteRetryAfter(resp)
            String err = resp.hasError() ? resp.getErrorMessage() : ""
            noteCloudFailure("homescreen: HTTP ${status} ${err}${describeHttpBody(resp)}")
            return
        }
        Map json = resp.json as Map
        if (!json) {
            noteCloudFailure("homescreen: empty response")
            return
        }
        String recovery = clearCloudFailures()
        state.remove("homescreen401Refreshes")
        int nNet = (json.networks ?: []).size()
        Map acc = (json.accessories ?: [:]) as Map
        int nCam = (json.cameras ?: []).size() + (json.owls ?: []).size() + (json.doorbells ?: []).size() + (json.superiors ?: []).size() + (acc.storm ?: []).size()
        logInfo "homescreen OK: ${nNet} networks, ${nCam} cameras"
        processHomescreen(json, recovery)
    } catch (Exception e) {
        noteCloudFailure("handleHomescreenResponse: ${e.message}")
    }
}

// recovery: the outage recovery line, used as the online reason on the poll that ends an outage.
private void processHomescreen(Map json, String recovery = null) {
    List<Map> allNetworks = (json.networks ?: []) as List<Map>
    rememberNetworks(allNetworks)
    Set<String> managed = managedNetworkIds()
    List<Map> networks = filterToNetworks(allNetworks, managed, true)
    List<Map> cameras = []

    // Normalize all camera-shaped entries to a single list, tagging type.
    ((json.cameras ?: []) as List<Map>).each { Map c -> cameras << tagType(c, "camera") }
    ((json.owls ?: []) as List<Map>).each { Map c -> cameras << tagType(c, "owl") }
    ((json.doorbells ?: []) as List<Map>).each { Map c -> cameras << tagType(c, "doorbell") }
    ((json.superiors ?: []) as List<Map>).each { Map c -> cameras << tagType(c, "superior") }
    Map accessories = (json.accessories ?: [:]) as Map
    ((accessories.storm ?: []) as List<Map>).each { Map c -> cameras << tagType(c, "storm") }

    List<Map> syncModules = filterToNetworks((json.sync_modules ?: []) as List<Map>, managed, false)
    cameras = filterToNetworks(cameras, managed, false)

    syncChildren(networks, cameras, syncModules)
    dispatchToChildren(networks, cameras, syncModules, recovery)
    checkArmExpectations(networks)
    updateHomescreenSummary(networks, cameras, syncModules)
    rotateSignalsFetch(cameras)
    fetchDueBatteryConfig(cameras)
    fetchDueUsbStatus(syncModules)
    fetchRecentClips()
}

// The battery voltage of a standard camera is only in /network/{net}/camera/{id}/config
// (`camera[0].battery_voltage`, hundredths of a volt per cell), the call blinkpy makes on every
// refresh and snell's driver once a day. One battery camera per poll is read, only when its last
// read is older than BATTERY_CONFIG_INTERVAL_MS, so a day costs one call per camera.
private void fetchDueBatteryConfig(List<Map> cameras) {
    if (!cameras) return
    Map<String, Object> readAt = (atomicState.batteryConfigAt ?: [:]) as Map<String, Object>
    long cutoff = now() - BATTERY_CONFIG_INTERVAL_MS
    Map due = cameras.find { Map c ->
        ((c.__type as String) ?: "camera") == "camera" && c.battery != null && c.id != null &&
            ((readAt[c.id.toString()] ?: 0L) as Number).longValue() < cutoff
    }
    if (!due) return
    String netId = (due.network_id ?: due.networkId)?.toString()
    if (netId) fetchCameraConfig(due.id.toString(), netId)
}

private void fetchCameraConfig(String cameraId, String networkId) {
    if (!networkId) return
    // Recorded before the answer so a failing camera is asked again after BATTERY_CONFIG_RETRY_MS,
    // not on every poll.
    Map<String, Object> readAt = (atomicState.batteryConfigAt ?: [:]) as Map<String, Object>
    readAt[cameraId] = now() - BATTERY_CONFIG_INTERVAL_MS + BATTERY_CONFIG_RETRY_MS
    atomicState.batteryConfigAt = readAt
    String url = "${restBase(state.tier as String)}/network/${networkId}/camera/${cameraId}/config"
    asynchttpGet("cameraConfigResponse", [
        uri        : url,
        headers    : bearerHeaders(),
        contentType: "application/json",
        timeout    : HTTP_TIMEOUT
    ], [cameraId: cameraId])
}

void cameraConfigResponse(resp, data) {
    checkVersion()
    String camId = data?.cameraId as String
    try {
        if (resp.hasError() || resp.getStatus() != 200) {
            String err = resp.hasError() ? resp.getErrorMessage() : "HTTP ${resp.getStatus()}"
            logWarn "camera config ${camId}: ${err}${describeHttpBody(resp)}"
            return
        }
        Map json = resp.json as Map
        Map cam = (json?.camera instanceof List && json.camera) ? (((List) json.camera)[0] as Map) : null
        Object volts = cam?.get("battery_voltage")
        if (!(volts instanceof Number)) {
            logWarn "camera config ${camId}: no battery voltage in the reply"
            return
        }
        Map<String, Object> readAt = (atomicState.batteryConfigAt ?: [:]) as Map<String, Object>
        readAt[camId] = now()
        atomicState.batteryConfigAt = readAt
        ChildDeviceWrapper child = getChildDevice("${DNI_PREFIX_CAMERA}${camId}")
        if (!child) return
        Map update = [batteryVoltage: (Number) volts]
        Object st = cam.get("battery_state") ?: cam.get("battery")
        if (st) update.batteryState = st.toString()
        logNet "camera config ${camId}: battery ${volts}"
        child.handleCameraUpdate(update)
    } catch (Exception e) {
        logError "cameraConfigResponse: ${e.message}"
    }
}

// How full the USB stick of a sync module is, and its state, are only in the module's
// local_storage/status. One module per poll is read, only when its last read is older than
// USB_STATUS_INTERVAL_MS. Modules without local storage turned on are never asked.
private void fetchDueUsbStatus(List<Map> syncModules) {
    Map<String, Object> readAt = (atomicState.usbStatusAt ?: [:]) as Map<String, Object>
    long cutoff = now() - USB_STATUS_INTERVAL_MS
    Map due = syncModules.find { Map sm ->
        sm.local_storage_enabled == true && sm.id != null && (sm.network_id ?: sm.networkId) != null &&
            ((readAt[(sm.network_id ?: sm.networkId).toString()] ?: 0L) as Number).longValue() < cutoff
    }
    if (!due) return
    String netId = (due.network_id ?: due.networkId).toString()
    readAt[netId] = now()
    atomicState.usbStatusAt = readAt
    asynchttpGet("usbStatusResponse", [
        uri        : "${restBase(state.tier as String)}/api/v1/accounts/${state.accountId}/networks/${netId}/sync_modules/${due.id}/local_storage/status",
        headers    : bearerHeaders(),
        contentType: "application/json",
        timeout    : HTTP_TIMEOUT
    ], [networkId: netId])
}

void usbStatusResponse(resp, data) {
    checkVersion()
    String netId = data?.networkId as String
    try {
        if (resp.hasError() || resp.getStatus() != 200) {
            String err = resp.hasError() ? resp.getErrorMessage() : "HTTP ${resp.getStatus()}"
            logWarn "USB storage status ${netId}: ${err}${describeHttpBody(resp)}"
            return
        }
        Map json = resp.json as Map
        logNet "USB storage status ${netId}: ${json}"
        Map update = [:]
        if (json?.usb_storage_used instanceof Number) update.usbStorageUsed = (Number) json.usb_storage_used
        if (json?.usb_state) update.usbState = json.usb_state.toString()
        if (update) getChildDevice("${DNI_PREFIX_NETWORK}${netId}")?.handleNetworkUpdate(update)
    } catch (Exception e) {
        logError "usbStatusResponse: ${e.message}"
    }
}

// Fetch /signals for one default camera per poll cycle, rotating through the
// eligible set. Picks up calibrated temperature (blinkpy `temperature_calibrated`).
// One extra async HTTP call per poll cycle — well under the 8-call cap.
private void rotateSignalsFetch(List<Map> cameras) {
    if (!cameras || cameras.size() == 0) return
    // /signals endpoint pattern only covers default cameras; mini/doorbell/etc
    // have their own per-type config endpoints we don't currently call.
    List<Map> eligible = cameras.findAll { ((it.__type as String) ?: "camera") == "camera" }
    if (eligible.size() == 0) return
    int cursor = ((atomicState.signalsCursor ?: 0) as Number).intValue()
    int idx = cursor % eligible.size()
    Map c = eligible[idx]
    String camId = c.id?.toString()
    String netId = (c.network_id ?: c.networkId)?.toString()
    if (camId && netId) {
        logTrace "/signals rotation: camera ${camId} (${idx + 1}/${eligible.size()})"
        fetchCameraSignals(camId, netId)
    }
    atomicState.signalsCursor = (idx + 1) % eligible.size()
}

// --- Managed networks ---
//
// One Blink account can hold networks at several sites; each hub picks the ones it manages
// (Hubitat's Hue and Ecobee integrations work the same way). No selection means all networks,
// so an install made before the setting behaves as before. Devices of a network taken out of the
// selection become orphans and are removed only by the "Remove orphaned devices" button.

// The networks seen on the last poll, id -> name, for the picker. Written only when it changes.
private void rememberNetworks(List<Map> networks) {
    Map<String, String> seen = [:]
    networks.each { Map n -> if (n.id != null) seen[n.id.toString()] = (n.name ?: "Network ${n.id}") as String }
    if (seen != (state.knownNetworks as Map)) state.knownNetworks = seen
}

// The selected network ids, or an empty set for "all".
private Set<String> managedNetworkIds() {
    return parseNetworkSelection(settings.managedNetworks)
}

// The page stores a list. A value saved some other way can arrive as one string, `a,b` or
// `["a","b"]`; read as a list, it would split into characters and match no network.
@CompileStatic
private static Set<String> parseNetworkSelection(Object value) {
    if (value == null) return [] as Set<String>
    if (value instanceof Collection) return ((Collection) value).collect { it.toString().trim() }.findAll { it } as Set<String>
    return value.toString().replaceAll(/[\[\]"\s]/, "").split(",").findAll { it } as Set<String>
}

private boolean networkManaged(String networkId) {
    Set<String> managed = managedNetworkIds()
    return managed.isEmpty() || (networkId != null && managed.contains(networkId))
}

// Keeps the items of the managed networks. A network entry carries its id in `id`; cameras and
// sync modules carry it in `network_id`. An empty selection keeps everything.
@CompileStatic
private static List<Map> filterToNetworks(List<Map> items, Set<String> managed, boolean isNetwork) {
    if (managed == null || managed.isEmpty()) return items
    return items.findAll { Map m ->
        Object id = isNetwork ? m.get("id") : (m.get("network_id") ?: m.get("networkId"))
        id != null && managed.contains(id.toString())
    }
}

@CompileStatic
private static Map tagType(Map c, String type) {
    Map copy = [:] as Map
    copy.putAll(c)
    copy.put("__type", type)
    return copy
}

private void syncChildren(List<Map> networks, List<Map> cameras, List<Map> syncModules) {
    Set<String> activeDnis = [] as Set<String>

    // Index sync modules by network for the per-network sync module facts.
    Map<String, Map> smByNetwork = [:]
    syncModules.each { Map sm ->
        String netId = (sm.network_id ?: sm.networkId)?.toString()
        if (netId) smByNetwork[netId] = sm
    }

    networks.each { Map n ->
        String netId = n.id?.toString()
        if (!netId) return
        String dni = "${DNI_PREFIX_NETWORK}${netId}"
        activeDnis << dni
        ChildDeviceWrapper child = getChildDevice(dni)
        if (!child) {
            String label = (n.name ?: "Blink Network ${netId}") as String
            logCfg "creating child: ${DRIVER_NETWORK} '${label}' (${dni})"
            try {
                child = addChildDevice("iamtrep", DRIVER_NETWORK, dni, [name: DRIVER_NETWORK, label: label])
            } catch (Exception e) {
                logError "create ${dni}: ${e.message}"
                return
            }
        }
        child.updateDataValue("networkId", netId)
        Map sm = smByNetwork[netId]
        if (sm?.serial) child.updateDataValue("syncModuleSerial", sm.serial as String)
    }

    cameras.each { Map c ->
        String camId = c.id?.toString()
        if (!camId) return
        String dni = "${DNI_PREFIX_CAMERA}${camId}"
        activeDnis << dni
        ChildDeviceWrapper child = getChildDevice(dni)
        if (!child) {
            String label = (c.name ?: "Blink Camera ${camId}") as String
            logCfg "creating child: ${DRIVER_CAMERA} '${label}' (${dni})"
            try {
                child = addChildDevice("iamtrep", DRIVER_CAMERA, dni, [name: DRIVER_CAMERA, label: label])
            } catch (Exception e) {
                logError "create ${dni}: ${e.message}"
                return
            }
        }
        child.updateDataValue("cameraId", camId)
        child.updateDataValue("networkId", (c.network_id ?: c.networkId)?.toString() ?: "")
        child.updateDataValue("cameraType", c.__type as String ?: "camera")
        // Blink's clip list names the camera in `device_name`; store
        // the Blink-side name so we can match clip entries back to this child.
        if (c.name != null) child.updateDataValue("blinkName", c.name.toString().trim())
    }

    // Orphan tracking (no auto-delete).
    // One whole-value write; the app is singleThreaded, so plain state would also do.
    List<Map> orphans = []
    getChildDevices().each { ChildDeviceWrapper c ->
        if (!activeDnis.contains(c.deviceNetworkId)) {
            orphans << [dni: c.deviceNetworkId, label: c.label ?: c.name, id: c.id]
        }
    }
    atomicState.orphanedDevices = orphans
}

private void dispatchToChildren(List<Map> networks, List<Map> cameras, List<Map> syncModules, String recovery = null) {
    Map<String, Map> smByNetwork = [:]
    syncModules.each { Map sm ->
        String netId = (sm.network_id ?: sm.networkId)?.toString()
        if (netId) smByNetwork[netId] = sm
    }

    int netsDispatched = 0
    int camsDispatched = 0
    int missingChildren = 0

    networks.each { Map n ->
        String netId = n.id?.toString()
        if (!netId) return
        ChildDeviceWrapper child = getChildDevice("${DNI_PREFIX_NETWORK}${netId}")
        if (!child) { missingChildren++; return }
        Map sm = smByNetwork[netId] ?: [:]
        Map update = [
            armed           : n.armed == true,
            online          : (sm.status ?: "unknown") as String,
            firmwareVersion : sm.fw_version ?: sm.firmware ?: "",
            syncModuleSerial: sm.serial ?: "",
            cameraCount     : countCamerasForNetwork(cameras, netId)
        ]
        // A child method that throws returns null here (the child logs it), so no try around these calls.
        child.handleNetworkUpdate(update)
        String sync = update.online as String
        if (sync.equalsIgnoreCase("offline")) child.updateHealth("offline", "sync module reports offline")
        else child.updateHealth("online", recovery ?: "reporting")
        netsDispatched++
    }

    String tier = state.tier as String
    String acct = state.accountId?.toString()
    cameras.each { Map c ->
        String camId = c.id?.toString()
        if (!camId) return
        ChildDeviceWrapper child = getChildDevice("${DNI_PREFIX_CAMERA}${camId}")
        if (!child) { missingChildren++; return }
        String rawStatus = c.status?.toString()
        if (rawStatus && !(rawStatus.toLowerCase() in ["online", "done", "offline"]) && UNKNOWN_CAMERA_STATUS.add(rawStatus)) {
            logWarn "camera status '${rawStatus}' is not known; passed through as is"
        }
        child.handleCameraUpdate(cameraSnapshot(c, tier, acct))
        if (((c.status ?: "") as String).equalsIgnoreCase("offline")) child.updateHealth("offline", "Blink reports the camera offline")
        else child.updateHealth("online", recovery ?: "reporting")
        camsDispatched++
    }

    logInfo "dispatched: ${netsDispatched} networks, ${camsDispatched} cameras${missingChildren > 0 ? ', ' + missingChildren + ' missing' : ''}"
}

@CompileStatic
private static int countCamerasForNetwork(List<Map> cameras, String netId) {
    int n = 0
    cameras.each { Map c ->
        String nid = (c.get("network_id") ?: c.get("networkId"))?.toString()
        if (nid == netId) n++
    }
    return n
}

@CompileStatic
private static Map cameraSnapshot(Map c, String tier, String accountId) {
    Map<String, Object> out = [:]
    // Note: `motion` is NOT derived from `c.motion_detected` — Blink doesn't
    // reliably populate that flag in the homescreen response. Motion events are
    // fired from the clip-list arrival path in recentClipsResponse,
    // matching blinkpy's sync_module.py behaviour (motion = a new clip arrived).
    out["motionEnabled"] = (c.get("enabled") == true)
    Object battery = c.get("battery_voltage")
    if (battery instanceof Number) {
        // Standard cameras leave it out of the homescreen; the daily /config read supplies it.
        out["batteryVoltage"] = (Number) battery
    }
    if (c.get("battery") != null) {
        out["batteryState"] = c.get("battery")?.toString()
    }
    Object temp = c.get("temperature")
    if (temp instanceof Number) out["temperature"] = (Number) temp
    Object wifi = c.get("wifi_strength")
    if (wifi instanceof Number) out["wifiSignal"] = (Number) wifi
    // Bar-scale indicators are nested under `signals` on the homescreen entry.
    // signals.lfr (1-5) = sync-module link strength.
    // signals.battery (1-3) = Blink's app-displayed battery bars.
    // signals.temp duplicates the top-level uncalibrated temp (we use the calibrated
    // value from the separate /signals endpoint via fetchCameraSignals instead).
    Map signals = (c.get("signals") instanceof Map) ? (Map) c.get("signals") : null
    if (signals != null) {
        Object lfr = signals.get("lfr")
        if (lfr instanceof Number) out["lfrSignal"] = (Number) lfr
        Object batBars = signals.get("battery")
        if (batBars instanceof Number) out["batteryBars"] = (Number) batBars
    }
    out["online"] = cameraOnline(c.get("status"))
    Object fw = c.get("fw_version") ?: c.get("firmware")
    if (fw) out["firmwareVersion"] = fw.toString()
    // AC power: passed through as string. Wired cameras (doorbells, floodlights)
    // populate this to indicate mains-power presence; battery-only cameras may omit it.
    Object acPower = c.get("ac_power")
    if (acPower != null) out["acPower"] = acPower.toString()
    // Thumbnail: c.thumbnail is a token (often a Unix timestamp integer) or a relative
    // path; assemble into a full URL per blinkpy's update_images logic. This is a
    // STILL IMAGE, not a recorded clip — true clip URLs come from the clip list (M2).
    Object thumb = c.get("thumbnail")
    if (thumb != null) {
        String url = buildThumbnailUrl(c, thumb, tier, accountId)
        if (url) out["lastThumbnailUrl"] = url
    }
    // When Blink last changed the camera's record: it moves with a new reading or a setting,
    // not on every check-in, and is not the clip time.
    Object updatedAt = c.get("updated_at")
    if (updatedAt) out["lastUpdated"] = updatedAt.toString()
    return out
}

@CompileStatic
private static String buildThumbnailUrl(Map c, Object thumb, String tier, String accountId) {
    if (thumb == null || !tier || !accountId) return null
    String s = thumb.toString()
    if (s.startsWith("http")) return s
    String netId = (c.get("network_id") ?: c.get("networkId"))?.toString()
    String camId = c.get("id")?.toString()
    // Blink's own `type` field is the slug Blink expects in the thumbnail URL
    // path (e.g. "catalina" for default cameras, "owl" for mini, etc.).
    // Our internal `__type` tag is for variant dispatch and is NOT the right
    // slug here — blinkpy `camera.py` uses config.get("type") directly.
    String type = (c.get("type") ?: c.get("__type") ?: "camera") as String
    if (!netId || !camId) return null
    String base = restBase(tier)
    // Numeric thumbnail token == Unix timestamp; assemble v3 media URL (blinkpy
    // camera.py update_images path).
    if (s ==~ /\d+/) {
        return "${base}/api/v3/media/accounts/${accountId}/networks/${netId}/${type}/${camId}/thumbnail/thumbnail.jpg?ts=${s}&ext="
    }
    // Old-API: relative path, append .jpg unless it already has the v3 query suffix.
    if (s.endsWith("&ext=")) {
        return s.startsWith("/") ? "${base}${s}" : "${base}/${s}"
    }
    String prefix = s.startsWith("/") ? "" : "/"
    return "${base}${prefix}${s}.jpg"
}

@CompileStatic
private static String restBase(String tier) {
    return REST_URL_TEMPLATE.replace("{tier}", tier ?: "prod")
}

// Blink reports a working camera as "online" or "done". Other values pass through unchanged.
@CompileStatic
private static String cameraOnline(Object status) {
    String s = status?.toString()
    if (!s) return "unknown"
    if (s.equalsIgnoreCase("online") || s.equalsIgnoreCase("done")) return "online"
    if (s.equalsIgnoreCase("offline")) return "offline"
    return s
}

private void updateHomescreenSummary(List<Map> networks, List<Map> cameras, List<Map> syncModules) {
    StringBuilder sb = new StringBuilder()
    sb.append("Last poll <b>${new Date().format('HH:mm:ss', location.timeZone)}</b> — ")
    sb.append("${networks.size()} networks, ${cameras.size()} cameras, ${syncModules.size()} sync modules<br>")
    networks.each { Map n ->
        String marker = (n.armed == true) ? "🔒" : "🔓"
        String state = (n.armed == true) ? "armed" : "disarmed"
        sb.append("&nbsp;&nbsp;${marker} <b>${htmlEsc(n.name ?: n.id)}</b> — ${state}<br>")
    }
    // atomicState: same async-chain reasoning as syncChildren's orphan write.
    atomicState.homescreenSummary = sb.toString()
}

// --- Child Callbacks ---

// Per-action command-verification budgets. Network arming completes within seconds;
// per-camera capture (clip, thumbnail) on a sleeping battery camera can take 30s+.
@Field static final int CMD_RETRY_NETWORK = 10  // 10 × 2s = 20s
@Field static final int CMD_RETRY_CAMERA  = 30  // 30 × 2s = 60s

void arm(String networkId) {
    checkVersion()
    logCmd "arming network ${networkId}"
    String path = "/api/v1/accounts/${state.accountId}/networks/${networkId}/state/arm"
    blinkPostAsync(path, "commandPostResponse", [label: "arm ${networkId}", maxAttempts: CMD_RETRY_NETWORK])
}

void disarm(String networkId) {
    checkVersion()
    logCmd "disarming network ${networkId}"
    String path = "/api/v1/accounts/${state.accountId}/networks/${networkId}/state/disarm"
    blinkPostAsync(path, "commandPostResponse", [label: "disarm ${networkId}", maxAttempts: CMD_RETRY_NETWORK])
}

void enableMotion(String cameraId) {
    checkVersion()
    Map cc = cameraContext(cameraId)
    if (!cc) { logWarn "enableMotion: unknown camera ${cameraId}"; return }
    if (cc.type != "camera") {
        logWarn "enableMotion not implemented for type=${cc.type} (camera ${cameraId})"
        return
    }
    String path = "/network/${cc.networkId}/camera/${cameraId}/enable"
    blinkPostAsync(path, "commandPostResponse", [label: "enableMotion ${cameraId}", maxAttempts: CMD_RETRY_NETWORK])
}

void disableMotion(String cameraId) {
    checkVersion()
    Map cc = cameraContext(cameraId)
    if (!cc) { logWarn "disableMotion: unknown camera ${cameraId}"; return }
    if (cc.type != "camera") {
        logWarn "disableMotion not implemented for type=${cc.type} (camera ${cameraId})"
        return
    }
    String path = "/network/${cc.networkId}/camera/${cameraId}/disable"
    blinkPostAsync(path, "commandPostResponse", [label: "disableMotion ${cameraId}", maxAttempts: CMD_RETRY_NETWORK])
}

void snapThumbnail(String cameraId) {
    checkVersion()
    Map cc = cameraContext(cameraId)
    if (!cc) { logWarn "snapThumbnail: unknown camera ${cameraId}"; return }
    if (cc.type != "camera") {
        logWarn "snapThumbnail not implemented for type=${cc.type} (camera ${cameraId})"
        return
    }
    String path = "/network/${cc.networkId}/camera/${cameraId}/thumbnail"
    blinkPostAsync(path, "commandPostResponse", [label: "snapThumbnail ${cameraId}", maxAttempts: CMD_RETRY_CAMERA])
}

void recordClip(String cameraId) {
    checkVersion()
    Map cc = cameraContext(cameraId)
    if (!cc) { logWarn "recordClip: unknown camera ${cameraId}"; return }
    if (cc.type != "camera") {
        logWarn "recordClip not implemented for type=${cc.type} (camera ${cameraId})"
        return
    }
    String path = "/network/${cc.networkId}/camera/${cameraId}/clip"
    blinkPostAsync(path, "commandPostResponse", [label: "recordClip ${cameraId}", maxAttempts: CMD_RETRY_CAMERA])
}

// --- Command verification (blinkpy wait_for_command pattern) ---

void commandPostResponse(resp, data) {
    checkVersion()
    String label = data?.label ?: "command"
    try {
        if (resp.hasError()) {
            logError "${label}: ${resp.getErrorMessage()}${describeHttpBody(resp)}"
            return
        }
        int status = resp.getStatus()
        if (status != 200) {
            logWarn "${label}: HTTP ${status}${describeHttpBody(resp)}"
            return
        }
        Map json = resp.json as Map
        Object cmdIdObj = json?.id
        String netId = (json?.network_id ?: json?.networkId)?.toString()
        if (cmdIdObj == null || !netId) {
            logCmd "${label} accepted (no command id); refreshing in 3s"
            runIn(3, "pollHomescreen")
            return
        }
        int cmdId = (cmdIdObj as Number).intValue()
        int maxAttempts = ((data?.maxAttempts ?: CMD_RETRY_NETWORK) as Number).intValue()
        logDebug "${label} accepted: networkId=${netId}, cmdId=${cmdId}, maxAttempts=${maxAttempts}"
        pollCommandStatus([networkId: netId, cmdId: cmdId, attempt: 0, label: label, maxAttempts: maxAttempts])
    } catch (Exception e) {
        logError "commandPostResponse: ${e.message}"
        runIn(3, "pollHomescreen")
    }
}

private void pollCommandStatus(Map ctx) {
    String url = "${restBase(state.tier as String)}/network/${ctx.networkId}/command/${ctx.cmdId}"
    asynchttpGet("commandStatusResponse", [
        uri        : url,
        headers    : bearerHeaders(),
        contentType: "application/json",
        timeout    : HTTP_TIMEOUT
    ], ctx)
}

void commandStatusResponse(resp, data) {
    checkVersion()
    Map ctx = data as Map
    int attempt = ((ctx.attempt ?: 0) as Number).intValue() + 1
    String label = (ctx.label ?: "command") as String

    int statusCode = 0
    boolean complete = false
    boolean gone = false
    try {
        if (resp.hasError()) {
            String body = describeHttpBody(resp)
            // Blink drops a command it had nothing to do for (disarming a disarmed network) and then answers
            // 404 "Command not found", code 906. Asking again can't change that; the next poll shows the state.
            if (resp.getStatus() == 404 && body.contains("906")) gone = true
            else logWarn "${label} cmd-status: ${resp.getErrorMessage()}${body}"
        } else {
            int httpStatus = resp.getStatus()
            if (httpStatus != 200) {
                logWarn "${label} cmd-status: HTTP ${httpStatus}${describeHttpBody(resp)}"
            } else {
                Map json = resp.json as Map
                statusCode = ((json?.status_code ?: 0) as Number).intValue()
                complete = json?.complete == true
            }
        }
    } catch (Exception e) {
        logWarn "commandStatusResponse parse: ${e.message}"
    }

    if (complete && statusCode == 908) {
        logCmd "${label} confirmed (${attempt} ${attempt == 1 ? 'check' : 'checks'})"
        pollHomescreen()
        return
    }
    if (gone) {
        logDebug "${label}: Blink no longer lists the command (906); checking the network state on the next poll"
        expectArmState(ctx)
        pollHomescreen()
        return
    }
    if (statusCode != 0 && statusCode != 908) {
        logError "${label} failed server-side: status_code=${statusCode}"
        pollHomescreen()
        return
    }
    int maxAttempts = ((ctx.maxAttempts ?: CMD_RETRY_NETWORK) as Number).intValue()
    if (attempt >= maxAttempts) {
        logWarn "${label} not confirmed after ${attempt} checks (cap=${maxAttempts}); checking the network state on the next poll"
        expectArmState(ctx)
        pollHomescreen()
        return
    }
    ctx.attempt = attempt
    runInMillis(2000, "pollCommandStatusDeferred", [data: ctx, overwrite: false])
}

// An arm or disarm whose command status can't confirm it is checked against the network's `armed` on the
// next homescreen poll (checkArmExpectations). Other commands (camera motion) are left to the poll as before.
private void expectArmState(Map ctx) {
    String label = (ctx.label ?: "") as String
    if (!(label.startsWith("arm ") || label.startsWith("disarm ")) || !ctx.networkId) return
    Map<String, Object> expect = (atomicState.armExpect ?: [:]) as Map<String, Object>
    expect[ctx.networkId.toString()] = [armed: label.startsWith("arm "), label: label]
    atomicState.armExpect = expect
}

private void checkArmExpectations(List<Map> networks) {
    Map<String, Object> expect = (atomicState.armExpect ?: [:]) as Map<String, Object>
    if (!expect) return
    networks.each { Map n ->
        Map e = expect.remove(n.id?.toString()) as Map
        if (e == null) return
        boolean armed = n.armed == true
        if (armed == (e.armed == true)) logCmd "${e.label} confirmed by the network state"
        else logWarn "${e.label} did not take: Blink reports the network ${armed ? 'armed' : 'disarmed'}"
    }
    atomicState.armExpect = expect
}

void pollCommandStatusDeferred(Map data) {
    checkVersion()
    pollCommandStatus(data)
}

void refreshNetwork(String networkId) {
    checkVersion()
    logDebug "refresh requested by network ${networkId}, triggering poll"
    Map<String, Object> readAt = (atomicState.usbStatusAt ?: [:]) as Map<String, Object>
    if (readAt.remove(networkId) != null) atomicState.usbStatusAt = readAt   // the poll reads the USB status again
    pollHomescreen()
}

void refreshCamera(String cameraId) {
    checkVersion()
    Map cc = cameraContext(cameraId)
    if (!cc) { pollHomescreen(); return }
    logDebug "refresh requested by camera ${cameraId}, fetching /signals, /config + homescreen"
    pollHomescreen()
    fetchCameraSignals(cameraId, cc.networkId as String)
    fetchCameraConfig(cameraId, cc.networkId as String)
}

private void fetchCameraSignals(String cameraId, String networkId) {
    if (!networkId) return
    String url = "${restBase(state.tier as String)}/network/${networkId}/camera/${cameraId}/signals"
    asynchttpGet("cameraSignalsResponse", [
        uri        : url,
        headers    : bearerHeaders(),
        contentType: "application/json",
        timeout    : HTTP_TIMEOUT
    ], [cameraId: cameraId])
}

void cameraSignalsResponse(resp, data) {
    checkVersion()
    try {
        if (resp.hasError()) {
            logWarn "signals ${data?.cameraId}: ${resp.getErrorMessage()}${describeHttpBody(resp)}"
            return
        }
        int status = resp.getStatus()
        if (status != 200) {
            logWarn "signals ${data?.cameraId}: HTTP ${status}${describeHttpBody(resp)}"
            return
        }
        Map json = resp.json as Map
        if (!json) return
        ChildDeviceWrapper child = getChildDevice("${DNI_PREFIX_CAMERA}${data.cameraId}")
        if (!child) return
        // The /signals endpoint only returns `{temp: <calibrated F>}` per blinkpy
        // (camera.py:281). Bar-scale lfr/wifi/battery come from homescreen, not
        // here. Use this to override the uncalibrated homescreen temperature.
        if (json.temp instanceof Number) {
            child.handleCameraUpdate([temperature: json.temp])
            logNet "signals ${data.cameraId}: calibrated temp=${json.temp}"
        }
    } catch (Exception e) {
        logError "cameraSignalsResponse: ${e.message}"
    }
}

// --- Recent clips (M2) ---
//
// Posts to /api/v4/accounts/{aid}/media?start_time=<ISO 8601> once per poll cycle, the clip
// list of the current Blink app. (GET /api/v1/.../media/changed still answers 200, but has listed
// no clip recorded after 2026-11-24.) The answer is `{media: [{device_name, media, created_at,
// deleted}, ...], pagination_key}`, newest first, 200 entries a page; the first page covers a
// window. Each new clip for a camera updates that child's lastClipUrl + lastClipTime attributes —
// the actual recorded video, distinct from the still-image lastThumbnailUrl.
private void fetchRecentClips() {
    if (!isAuthenticated() || !state.accountId || !state.tier) return
    long sentAt = now().intdiv(1000L)
    long oldest = sentAt - CLIP_INITIAL_WINDOW_SEC
    long cursor = Math.max(((atomicState.lastClipFetchTime ?: oldest) as Number).longValue(), oldest)
    long sinceUnix = cursor - CLIP_OVERLAP_SEC
    // ISO 8601 with a UTC offset ("YYYY-MM-DDTHH:MM:SS+0000"), in the `query:` map and NOT inline
    // in the URI: asynchttpGet was seen to drop an inline query string on 2.5.1.x.
    String sinceIso = new Date(sinceUnix * 1000L).format("yyyy-MM-dd'T'HH:mm:ssZ", TimeZone.getTimeZone("UTC"))
    String url = "${restBase(state.tier as String)}/api/v4/accounts/${state.accountId}/media"
    logTrace "fetchRecentClips: since=${sinceIso}"
    asynchttpPost("recentClipsResponse", [
        uri               : url,
        query             : [start_time: sinceIso],
        headers           : bearerHeaders(),
        body              : "{}",
        requestContentType: "application/json",
        contentType       : "application/json",
        timeout           : HTTP_TIMEOUT
    ], [sentAt: sentAt, since: sinceIso])
}

// Whether a clip's created_at is before the window. Both are UTC, so their first 19 characters
// (YYYY-MM-DDTHH:MM:SS) compare as text. A camera with no lastClipTime would otherwise report an old
// clip as motion if the list ever reaches further back than it was asked.
@CompileStatic
private static boolean clipBefore(String createdAt, String sinceIso) {
    if (!createdAt || !sinceIso) return false
    return createdAt.take(19).toString() < sinceIso.take(19).toString()
}

// Blink records a live view session as a clip too, with source and event_type "liveview" ("pir" for
// motion). Someone watching is not motion. Any other or missing value counts as motion.
@CompileStatic
private static boolean liveViewClip(Map entry) {
    return "liveview".equalsIgnoreCase((entry.get("event_type") ?: entry.get("source"))?.toString())
}

// The path of a clip's address. The list gives a full URL; the region's own host is used in its place.
@CompileStatic
private static String clipPath(Object media) {
    String path = media?.toString()?.replaceFirst("^https?://[^/]+", "")
    return path?.startsWith("/") ? path : null
}

// Where the next clip-list window starts. A transient failure keeps the old cursor so the
// clips of that window are asked for again, bounded to maxLookbackSec so a long outage does not
// grow the window without limit.
private static long nextClipCursor(long oldCursor, long sentAt, boolean transientError, long maxLookbackSec) {
    if (!transientError) return sentAt
    return Math.max(oldCursor, sentAt - maxLookbackSec)
}

void recentClipsResponse(resp, data) {
    checkVersion()
    // The window ends when the request was sent: a clip recorded while it was in flight stays in the next window.
    long fetchedAt = ((data?.sentAt ?: now().intdiv(1000L)) as Number).longValue()
    boolean transientError = false
    List<Map> media = []
    Map<String, Map> latestByName = [:]
    Map<String, String> motionByName = [:]   // start of each camera's latest clip that isn't a live view
    String errorMsg = null

    try {
        if (resp.hasError()) {
            errorMsg = "error: ${resp.getErrorMessage()}${describeHttpBody(resp)}"
            transientError = isTransientStatus(resp.getStatus())
        } else {
            int status = resp.getStatus()
            if (status != 200) {
                errorMsg = "HTTP ${status}${describeHttpBody(resp)}"
                transientError = isTransientStatus(status)
            } else {
                Map json = resp.json as Map
                if (!(json?.media instanceof List)) throw new IllegalStateException("no media list in the reply")
                media = json.media as List<Map>
                // Pick the latest non-deleted clip per Blink camera name. Entries without a video are not clips.
                media.each { Map entry ->
                    if (entry.deleted == true || !entry.media) return
                    String name = entry.device_name?.toString()?.trim()
                    if (!name) return
                    String t = entry.created_at?.toString()
                    if (clipBefore(t, data?.since as String)) return
                    if (!liveViewClip(entry)) {
                        String m = motionByName[name]
                        if (m == null || (t ?: "") > m) motionByName[name] = t ?: ""
                    }
                    Map prev = latestByName[name]
                    String prevT = prev?.get("_t") as String
                    if (prev == null || (t != null && (prevT == null || t > prevT))) {
                        Map copy = [:]
                        copy.putAll(entry)
                        copy.put("_t", t)
                        latestByName[name] = copy
                    }
                }
            }
        }
    } catch (Exception e) {
        errorMsg = "parse: ${e.message}"
        transientError = true
    }

    // Dispatch motion (and lastClipUrl/lastClipTime when applicable) to every Blink Camera
    // child, including motion=inactive when nothing arrived. The child sends it only when it
    // changed. An error response says nothing about motion, so nothing is sent for it.
    String base = "${restBase(state.tier as String)}"
    int active = 0, inactive = 0, missingName = 0
    Set<String> activeNames = [] as Set<String>
    getChildDevices().each { ChildDeviceWrapper child ->
        if (errorMsg) return
        if (!child.deviceNetworkId?.startsWith(DNI_PREFIX_CAMERA)) return
        if (!networkManaged(child.getDataValue("networkId"))) return   // orphan of a deselected network
        String blinkName = child.getDataValue("blinkName")?.trim()
        if (!blinkName) { missingName++; return }
        Map entry = latestByName[blinkName]
        // The window overlaps the previous one, so a clip already reported comes back: skip it.
        String clipTime = entry?.get("_t") as String
        String lastClipTime = child.currentValue("lastClipTime") as String
        if (clipTime && lastClipTime && clipTime <= lastClipTime) entry = null
        String motionTime = (entry != null) ? motionByName[blinkName] : null
        boolean moved = motionTime != null && !(motionTime && lastClipTime && motionTime <= lastClipTime)
        Map update = [motion: moved ? "active" : "inactive"]
        if (moved) {
            activeNames << blinkName
            active++
        } else {
            inactive++
        }
        if (entry != null) {
            String path = clipPath(entry.media)
            if (path) update.lastClipUrl = "${base}${path}".toString()
            if (entry._t) update.lastClipTime = entry._t as String
        }
        child.handleCameraUpdate(update)
    }

    // Visibility: log on every response so we can diagnose silence vs. response issues.
    long cursor = ((atomicState.lastClipFetchTime ?: 0L) as Number).longValue()
    String sinceIsoForLog = (data?.since ?: new Date(cursor * 1000L).format("yyyy-MM-dd'T'HH:mm:ssZ", TimeZone.getTimeZone("UTC"))) as String
    if (errorMsg) {
        logWarn "clips fetch (since=${sinceIsoForLog}): ${errorMsg}"
    } else {
        String activeSuffix = activeNames.isEmpty() ? "" : " — motion=active on ${activeNames.join(', ')}"
        String missingSuffix = (missingName > 0) ? ", ${missingName} cameras missing blinkName" : ""
        logInfo "clips fetch (since=${sinceIsoForLog}): ${media.size()} entries, ${active} active, ${inactive} inactive${missingSuffix}${activeSuffix}"
    }

    // A refused request (4xx) moves the cursor on so a bad window cannot block it for good.
    atomicState.lastClipFetchTime = nextClipCursor(cursor, fetchedAt, transientError, CLIP_INITIAL_WINDOW_SEC)
}

// --- Notification flags (M1) ---
//
// Blink keeps an account-wide notification posture (low-battery alerts,
// camera-offline alerts, motion alerts, etc.) — toggled in the Blink mobile
// app's settings. Read/write surface is GET/POST to
// /api/v1/accounts/{aid}/notifications/configuration. The Hubitat-side
// pattern: fetch flags after auth (and on-demand via the Refresh button);
// surface each flag as a bool preference under the manager app; on Done,
// diff settings against atomicState and POST changed flags.

void fetchNotificationFlags() {
    checkVersion()
    if (!isAuthenticated() || !state.accountId || !state.tier) return
    String url = "${restBase(state.tier as String)}/api/v1/accounts/${state.accountId}/notifications/configuration"
    logNet "fetching notification flags"
    asynchttpGet("notificationFlagsResponse", [
        uri        : url,
        headers    : bearerHeaders(),
        contentType: "application/json",
        timeout    : HTTP_TIMEOUT
    ])
}

void notificationFlagsResponse(resp, data) {
    checkVersion()
    try {
        if (resp.hasError()) {
            logWarn "notification flags: ${resp.getErrorMessage()}${describeHttpBody(resp)}"
            return
        }
        int status = resp.getStatus()
        if (status != 200) {
            logWarn "notification flags: HTTP ${status}${describeHttpBody(resp)}"
            return
        }
        Map json = resp.json as Map
        if (!json) return
        // Response shape: blinkpy POSTs {notifications: {...}}; the GET likely
        // mirrors that. Be defensive and accept either {notifications: {...}}
        // or {...} directly.
        Map flagsMap = (json.notifications instanceof Map) ? (json.notifications as Map) : json
        Map<String, Boolean> clean = [:]
        flagsMap.each { k, v ->
            if (v instanceof Boolean) {
                clean[k.toString()] = (Boolean) v
            } else if (v instanceof String && (v == "true" || v == "false")) {
                clean[k.toString()] = (v == "true")
            }
        }
        atomicState.notificationFlags = clean
        // Mirror to settings so the prefs UI reflects current server state,
        // not stale user-side toggles.
        clean.each { String name, Boolean value ->
            app.updateSetting("notif_${name}", [value: value, type: "bool"])
        }
        logInfo "fetched ${clean.size()} notification flags"
    } catch (Exception e) {
        logError "notificationFlagsResponse: ${e.message}"
    }
}

private void pushNotificationFlagChanges() {
    if (!isAuthenticated() || !state.accountId) return
    Map current = (atomicState.notificationFlags ?: [:]) as Map
    if (current.size() == 0) return
    Map<String, Boolean> changes = [:]
    current.each { String name, Object oldVal ->
        Object newVal = settings["notif_${name}"]
        if (newVal != null && (newVal as boolean) != (oldVal as boolean)) {
            changes[name] = (newVal as boolean)
        }
    }
    if (changes.size() == 0) {
        logTrace "no notification flag changes to push"
        return
    }
    setNotificationFlags(changes)
}

private void setNotificationFlags(Map changes) {
    String url = "${restBase(state.tier as String)}/api/v1/accounts/${state.accountId}/notifications/configuration"
    String body = groovy.json.JsonOutput.toJson([notifications: changes])
    logCmd "updating notification flags: ${changes.keySet().join(', ')}"
    asynchttpPost("notificationUpdateResponse", [
        uri               : url,
        headers           : bearerHeaders(),
        body              : body,
        requestContentType: "application/json",
        contentType       : "application/json",
        timeout           : HTTP_TIMEOUT
    ], [changes: changes])
}

void notificationUpdateResponse(resp, data) {
    checkVersion()
    try {
        if (resp.hasError()) {
            logError "notification update: ${resp.getErrorMessage()}${describeHttpBody(resp)}"
            return
        }
        int status = resp.getStatus()
        if (status != 200) {
            logWarn "notification update: HTTP ${status}${describeHttpBody(resp)}"
            return
        }
        Map changes = (data?.changes ?: [:]) as Map
        Map flags = (atomicState.notificationFlags ?: [:]) as Map
        flags.putAll(changes)
        atomicState.notificationFlags = flags
        logCmd "notification flags updated: ${changes.keySet().join(', ')}"
    } catch (Exception e) {
        logError "notificationUpdateResponse: ${e.message}"
    }
}

private Map cameraContext(String cameraId) {
    ChildDeviceWrapper child = getChildDevice("${DNI_PREFIX_CAMERA}${cameraId}")
    if (!child) return null
    return [
        networkId: child.getDataValue("networkId"),
        type     : child.getDataValue("cameraType") ?: "camera"
    ]
}

// --- API HTTP ---

private void blinkPostAsync(String path, String handler, Map context) {
    if (!isAuthenticated() || !state.tier) {
        logWarn "blinkPostAsync: not authenticated"
        return
    }
    ensureValidToken()
    String url = "${restBase(state.tier as String)}${path}"
    Map req = [
        uri               : url,
        headers           : bearerHeaders(),
        body              : "{}",
        requestContentType: "application/json",
        contentType       : "application/json",
        timeout           : HTTP_TIMEOUT
    ]
    asynchttpPost(handler, req, context)
}

private Map bearerHeaders() {
    return [
        "User-Agent"   : UA_TOKEN,
        "Authorization": "Bearer ${readSecret("accessToken")}",
        "Accept"       : "application/json"
    ]
}

// Extract the response body from an async HTTP response on a non-2xx path, so
// non-200 log lines surface the actual server message (e.g. "{"message":"Camera
// disabled","code":900}") instead of just an opaque status code. Returns a
// pre-prefixed " body=..." string for direct concatenation into a log message,
// or empty string when no body is available. Capped at 400 chars so a large
// HTML error page doesn't blow up the log.
private String describeHttpBody(resp) {
    if (!resp) return ""
    String body = null
    // 4xx/5xx responses populate getErrorData(); 2xx and IOError paths populate
    // getData() / resp.data. Try all three in sequence for portability across
    // hub firmware versions.
    try { body = resp.getErrorData()?.toString() } catch (Exception ignored) {}
    if (!body) {
        try { body = resp.getData()?.toString() } catch (Exception ignored) {}
    }
    if (!body) {
        try { body = resp.data?.toString() } catch (Exception ignored) {}
    }
    return (body && body.length() > 0) ? " body=${body.take(400)}" : ""
}

// --- Cloud outage handling ---

private boolean isTransientStatus(int status) {
    return status < 100 || status == 408 || status == 429 || status >= 500
}

// Warn below FAILURE_ERROR_THRESHOLD, one error at it, then a warn every OUTAGE_REMINDER_MS.
private void noteCloudFailure(String msg) {
    long t = now()
    Map streak = (state.cloudStreak ?: [:]) as Map
    int n = ((streak.count ?: 0) as int) + 1
    long since = (streak.since ?: t) as long
    Map updated = [count: n, since: since, reminded: streak.reminded]
    if (n < FAILURE_ERROR_THRESHOLD) {
        logWarn "${msg} (failure ${n}/${FAILURE_ERROR_THRESHOLD})"
    } else if (n == FAILURE_ERROR_THRESHOLD) {
        logError "Blink cloud unreachable since ${formatClock(since)}: ${msg}"
        updated.reminded = t
        markChildrenOffline("Blink cloud unreachable")
    } else if (t - ((streak.reminded ?: 0L) as long) >= OUTAGE_REMINDER_MS) {
        logWarn "Blink cloud still unreachable after ${formatDuration(t - since)} (${n} failures): ${msg}"
        updated.reminded = t
    } else {
        logDebug "${msg} (failure ${n})"
    }
    state.cloudStreak = updated
}

// Returns the recovery line when this poll ends a declared outage, else null.
private String clearCloudFailures() {
    Map streak = state.cloudStreak as Map
    if (!streak) return null
    int n = (streak.count ?: 0) as int
    String recovery = null
    if (n >= FAILURE_ERROR_THRESHOLD) {
        recovery = "Blink cloud back after ${formatDuration(now() - (streak.since as long))} (${n} failures)"
        logInfo recovery
    } else {
        logDebug "Blink cloud recovered after ${n} failure(s)"
    }
    state.remove("cloudStreak")
    return recovery
}

// The next successful homescreen poll restores each child's health.
private void markChildrenOffline(String reason) {
    getChildDevices().each { ChildDeviceWrapper child ->
        child.updateHealth("offline", reason)
    }
}

// Honors a Retry-After in seconds by skipping polls until then.
private void noteRetryAfter(resp) {
    String v = null
    try {
        v = resp.getHeaders()?.find { k, val -> (k as String)?.equalsIgnoreCase("Retry-After") }?.value as String
    } catch (Exception e) {
        return
    }
    noteRetryAfterSeconds(v)
}

// A Retry-After header's value in seconds, from an async response or a sync exception.
private void noteRetryAfterSeconds(String v) {
    Long secs = v?.trim()?.isLong() ? v.trim().toLong() : null
    if (secs == null || secs <= 0) return
    long ms = Math.min(secs * 1000L, RETRY_AFTER_MAX_MS)
    state.cloudPausedUntil = now() + ms
    logWarn "Blink asked to retry after ${secs} s; polling paused until ${formatClock(now() + ms)}"
}

private String formatClock(long t) {
    return new Date(t).format("yyyy-MM-dd HH:mm", location.timeZone)
}

private static String formatDuration(long ms) {
    long minutes = ms.intdiv(60000L)
    if (minutes < 60) return "${minutes} min"
    return "${minutes.intdiv(60L)} h ${minutes % 60} min"
}

// --- Auth State ---

// Keeps tier/accountId/hardwareId for one-click re-auth; clearAuthState() wipes those too.
void logout() {
    logInfo "disconnecting from Blink"
    unschedule()
    clearTokensOnly()
    cleanupEphemeralState()
    atomicState.remove("homescreenSummary")
    atomicState.remove("orphanedDevices")
    state.remove("cloudStreak")
    state.remove("cloudPausedUntil")
    markChildrenOffline("disconnected from Blink")
}

private boolean isAuthenticated() {
    return hasSecret("accessToken") && hasSecret("refreshToken")
}

// The tokens are kept encrypted with the hub's key unless encryptSecrets is off, so the app's state
// page doesn't show them. A hub migration loses the key: turn encryption off before one, or log in
// again after it.

private void clearAuthState() {
    logout()
    state.remove("tier")
    state.remove("accountId")
    state.remove("hardwareId")
}

private void clearTokensOnly() {
    writeSecret("accessToken", null)
    writeSecret("refreshToken", null)
    state.remove("tokenExpiry")
}

private void cleanupEphemeralState() {
    LOGIN_SESSION.remove(app.id.toString())
    // Versions before 1.1.7 kept the handshake in state.
    state.remove("codeVerifier")
    state.remove("cookieJar")
    state.remove("csrfToken")
    state.remove("needs2fa")
    app.removeSetting("blinkPassword")
    app.removeSetting("blinkPin")
}

// --- PKCE ---

private Map generatePkce() {
    String seed = (UUID.randomUUID().toString().replaceAll("-", "") +
                   UUID.randomUUID().toString().replaceAll("-", "")).toLowerCase()
    String verifier = base64UrlEncode(seed.getBytes("UTF-8"))
    if (verifier.size() > 128) verifier = verifier.substring(0, 128)
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes("UTF-8"))
    String challenge = base64UrlEncode(digest)
    return [verifier: verifier, challenge: challenge]
}

@CompileStatic
private static String base64UrlEncode(byte[] data) {
    return data.encodeBase64().toString()
        .replace("=", "")
        .replace("+", "-")
        .replace("/", "_")
}

// --- URL Building ---

private String buildAuthorizeUrl(String challenge) {
    String qs = toQueryString([
        app_brand            : APP_BRAND,
        app_version          : BLINK_CLIENT_APP_VERSION,
        client_id            : CLIENT_ID,
        code_challenge       : challenge,
        code_challenge_method: "S256",
        device_brand         : "Apple",
        device_model         : "iPhone16,1",
        device_os_version    : "26.1",
        hardware_id          : state.hardwareId,
        redirect_uri         : REDIRECT_URI,
        response_type        : "code",
        scope                : SCOPE
    ])
    return "${OAUTH_BASE_URL}/oauth/v2/authorize?${qs}"
}

@CompileStatic
private static String toQueryString(Map params) {
    return params.collect { k, v ->
        "${URLEncoder.encode(k.toString(), 'UTF-8')}=${URLEncoder.encode(v.toString(), 'UTF-8')}"
    }.join("&")
}

// --- HTTP Headers ---

@CompileStatic
private static Map headersHtmlGet() {
    return [
        "User-Agent"     : UA_HTML,
        "Accept"         : "text/html,application/xhtml+xml,application/xml;q=0.9",
        "Accept-Language": "en-US,en;q=0.9"
    ]
}

private Map headersHtmlGetWithCookie() {
    Map h = headersHtmlGet()
    h["Cookie"] = cookieHeader()
    return h
}

private Map headersHtmlPostWithCookie() {
    return [
        "User-Agent"     : UA_HTML,
        "Accept"         : "*/*",
        "Accept-Language": "en-US,en;q=0.9",
        "Content-Type"   : "application/x-www-form-urlencoded",
        "Origin"         : OAUTH_BASE_URL,
        "Referer"        : "${OAUTH_BASE_URL}/oauth/v2/signin" as String,
        "Cookie"         : cookieHeader()
    ]
}

// --- HTTP No-Redirect ---

private String httpGetNoRedirect(String url, Map headers) {
    String body = ""
    try {
        httpGet([
            uri             : url,
            headers         : headers,
            textParser      : true,
            followRedirects : false,
            timeout         : HTTP_TIMEOUT
        ]) { resp ->
            captureCookies(resp)
            body = readResponseBody(resp) ?: ""
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        try { captureCookies(e.response) } catch (Exception ignored) {}
        body = readResponseBody(e.response) ?: ""
    } catch (Exception e) {
        logNet "httpGetNoRedirect: non-HTTP exception: ${e.message}, falling back"
        try {
            httpGet([
                uri        : url,
                headers    : headers,
                textParser : true,
                timeout    : HTTP_TIMEOUT
            ]) { resp ->
                captureCookies(resp)
                body = readResponseBody(resp) ?: ""
            }
        } catch (Exception ignored) {}
    }
    return body
}

private String readResponseBody(resp) {
    if (!resp) return null
    try { return resp.data?.text } catch (Exception ignored) {}
    try { return resp.data?.toString() } catch (Exception ignored) {}
    return null
}

// --- Cookie Management ---

private void captureCookies(response) {
    if (!response) return
    if (!loginSession().cookieJar) loginSession().cookieJar = [:]

    try {
        response.headers?.each { header ->
            String name = headerName(header)
            if (name?.equalsIgnoreCase("Set-Cookie")) {
                String val = headerValue(header)
                if (val) storeCookie(val)
            }
        }
    } catch (Exception e) {
        logTrace "cookie iter failed: ${e.message}"
    }

    try {
        def sc = response.headers?."Set-Cookie"
        if (sc) {
            if (sc instanceof List) {
                ((List) sc).each { storeCookie(it.toString()) }
            } else {
                storeCookie(sc.toString())
            }
        }
    } catch (Exception e) {
        logTrace "cookie direct failed: ${e.message}"
    }
}

private static String headerName(header) {
    try { return header.name } catch (Exception ignored) {}      // HttpClient 4.5: org.apache.http.Header
    try { return header.getName() } catch (Exception ignored) {}
    try { return header.key } catch (Exception ignored) {}        // 2.5.1.x/HttpClient 5.6: LinkedHashMap$Entry
    return null
}

private static String headerValue(header) {
    try { return header.value } catch (Exception ignored) {}
    try { return header.getValue() } catch (Exception ignored) {}
    return null
}

private void storeCookie(String setCookieValue) {
    if (!setCookieValue) return
    String mainPart = setCookieValue.split(";")[0].trim()
    String[] parts = mainPart.split("=", 2)
    if (parts.length == 2) {
        Map jar = (loginSession().cookieJar ?: [:]) as Map
        jar[parts[0].trim()] = parts[1].trim()
        loginSession().cookieJar = jar
    }
}

private String cookieHeader() {
    Map jar = (loginSession().cookieJar ?: [:]) as Map
    if (jar.isEmpty()) return ""
    return jar.collect { k, v -> "${k}=${v}" }.join("; ")
}

// --- HTML Parsing ---

@CompileStatic
private static String extractCsrfFromHtml(String html) {
    if (!html) return null

    java.util.regex.Matcher matcher = html =~ /"csrf-token"\s*:\s*"([^"]+)"/
    if (matcher.find() && matcher.group(1).length() >= 20) return matcher.group(1)

    matcher = html =~ /"csrfToken"\s*:\s*"([^"]+)"/
    if (matcher.find() && matcher.group(1).length() >= 20) return matcher.group(1)

    matcher = html =~ /name=["']csrf-token["']\s+value=["']([^"']+)["']/
    if (matcher.find()) return matcher.group(1)

    matcher = html =~ /name=["']_?csrf["']\s*value=["']([^"']+)["']/
    if (matcher.find()) return matcher.group(1)

    matcher = html =~ /value=["']([^"']+)["']\s*name=["']_?csrf["']/
    if (matcher.find()) return matcher.group(1)

    matcher = html =~ /name="csrf[_-]?token"[^>]*content="([^"]+)"/
    if (matcher.find()) return matcher.group(1)

    matcher = html =~ /data-csrf="([^"]+)"/
    if (matcher.find()) return matcher.group(1)

    return null
}

@CompileStatic
private static String extractCodeFromUrl(String url) {
    if (!url) return null
    java.util.regex.Matcher matcher = url =~ /[?&]code=([^&\s"]+)/
    return matcher.find() ? matcher.group(1) : null
}

private String getRedirectLocation(response) {
    try {
        def location = response?.headers?.find { headerName(it)?.equalsIgnoreCase("Location") }
        return location ? headerValue(location) : null
    } catch (Exception ignored) {
        return null
    }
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
