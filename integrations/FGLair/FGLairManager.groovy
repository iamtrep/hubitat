// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 * FGLair Manager — Parent Integration App
 *
 * Authenticates against the Ayla Networks IoT platform (Fujitsu FGLair cloud),
 * discovers Fujitsu indoor units, polls properties on a schedule, and dispatches
 * state to child FujitsuMiniSplit drivers.
 *
 * Protocol facts lifted from ayla-iot-unofficial (MIT) — endpoints, body shapes,
 * integer codes. No source incorporated.
 */

import com.hubitat.app.ChildDeviceWrapper
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

definition(
    name: "FGLair Manager",
    namespace: "iamtrep",
    author: "pj",
    description: "Fujitsu FGLair mini-split integration (Ayla Networks cloud)",
    menu: "Integrations",
    category: "Climate Control",
    singleInstance: true,
    // Async callbacks read-modify-write shared state (tokens, queues, counters).
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/integrations/FGLair/FGLairManager.groovy",
    documentationLink: "https://github.com/iamtrep/hubitat/tree/main/integrations/FGLair",
    iconUrl: "",
    iconX2Url: ""
)

@Field static final String CODE_VERSION = "0.6.2"

// Region-specific Ayla endpoints + app credentials, lifted from
// ayla-iot-unofficial/src/ayla_iot_unofficial/const.py and fujitsu_consts.py.
// app_id/app_secret are Fujitsu-FGLair-specific identifiers.
@Field static final Map<String, Map<String, String>> REGION = [
    us: [
        userField : "https://user-field.aylanetworks.com",
        ads       : "https://ads-field.aylanetworks.com",
        appId     : "CJIOSP-id",
        appSecret : "CJIOSP-Vb8MQL_lFiYQ7DKjN0eCFXznKZE"
    ],
    eu: [
        userField : "https://user-field-eu.aylanetworks.com",
        ads       : "https://ads-eu.aylanetworks.com",
        appId     : "FGLair-eu-id",
        appSecret : "FGLair-eu-gpFbVBRoiJ8E3fWljDR_Q74YONQ"
    ]
]

@Field static final String DNI_PREFIX_UNIT = "fglair-unit-"
@Field static final String DRIVER_UNIT = "Fujitsu Mini-Split"

@Field static final long TOKEN_REFRESH_BUFFER_MS = 300_000L
@Field static final int HTTP_TIMEOUT = 15
@Field static final int DEBUG_LOG_TIMEOUT = 1800
// Transient cloud failures (timeouts, 5xx) log at warn until this many in a row,
// then once at error, then at warn every OUTAGE_REMINDER_MS until they clear.
@Field static final int FAILURE_ERROR_THRESHOLD = 5
@Field static final long OUTAGE_REMINDER_MS = 3_600_000L
// Longest Retry-After honored, so a bad header can't stop polling for good.
@Field static final long RETRY_AFTER_MAX_MS = 3_600_000L
// A refresh or sign-in older than this is treated as lost, so a new one may start.
@Field static final long AUTH_INFLIGHT_MS = 30_000L
// Consecutive 401s, each followed by a successful refresh, before auth is halted.
@Field static final int AUTH_REJECT_LIMIT = 3
// Wait after a refused automatic sign-in; it doubles with each refusal up to the maximum.
@Field static final long LOGIN_BACKOFF_MIN_MS = 120_000L
@Field static final long LOGIN_BACKOFF_MAX_MS = 1_800_000L
// display_temperature / outdoor_temperature are "sensed" properties: the Ayla cloud
// only returns a fresh reading after the unit is told to wake its sensors (refresh=1).
// Without that, a plain GET serves the last cached value — which the cloud refreshes
// on its own roughly once a day, so the temps look frozen. Each unit is woken at most
// once per settings.sensedMinutes, never per poll: per-poll trigger writes jammed the
// per-DSN write queue in v0.1.1/v0.1.2. The next GET picks up the woken values.
@Field static final List<String> SENSED_MINUTES = ["10", "15", "30", "60"]
// Floor between wakes of one unit when refresh() is called repeatedly.
@Field static final long MANUAL_WAKE_MIN_MS = 60_000L
// A unit that leaves wakes unanswered for this many wake intervals is offline.
@Field static final int SILENT_WAKES = 3
// Written only by the unit, whatever direction the cloud gives them.
@Field static final List<String> UNIT_WRITTEN = ["display_temperature", "outdoor_temperature", "op_status"]
// The cloud's value for a property the unit doesn't have.
@Field static final String NOT_AVAILABLE = "65535"
// Delay between a manual wake and the GET that reads the woken values.
@Field static final int MANUAL_WAKE_READ_DELAY = 15
// Property GETs in flight at once during a poll; the platform caps an app at 8
// concurrent async calls, and wakes, writes and auth calls need headroom.
@Field static final int MAX_PROPERTY_FETCHES = 4
// A poll with no request sent or answered for this long has nothing left in
// flight (every request times out after HTTP_TIMEOUT, 15 s), so a new one may start.
@Field static final long POLL_IDLE_MS = 20_000L
// Sensor wakes sent per poll tick. Units still due wait for the next tick.
@Field static final int MAX_WAKES_PER_TICK = 2
// Longest response body echoed to debug logs.
@Field static final int LOG_BODY_MAX = 200
// A write queued behind a token refresh is dropped if the refresh takes longer;
// sending it later would replay a command the user has moved on from.
@Field static final long PENDING_WRITE_MAX_MS = 120_000L
// Poll pipeline (gen, queue, inFlight, lastActivity). In memory: its async
// callbacks don't survive a reboot or code update, so neither should it.
// One map is enough because the app is singleInstance.
@Field static final Map<String, Object> POLL = new ConcurrentHashMap<String, Object>()
// Platform cap on concurrent async calls per app. Every request is counted in
// REQ.inFlight; each path leaves slots free for the ones that matter more:
// token calls always go, writes keep 1 free, wakes and single-unit reads keep 2.
@Field static final int ASYNC_CAP = 8
@Field static final Map<String, Object> REQ = new ConcurrentHashMap<String, Object>()
// Decrypted password and tokens, kept in memory only (shared/secret-store-app.groovy)
@Field static final ConcurrentHashMap<String, List<String>> SECRET_CACHE = new ConcurrentHashMap<>()

preferences {
    page(name: "mainPage")
    page(name: "loginPage")
    page(name: "discoveredPropertiesPage")
    page(name: "confirmRemoveOrphansPage")
    page(name: "removeOrphansPage")
    page(name: "confirmDisconnectPage")
    page(name: "disconnectPage")
}

Map mainPage() {
    dynamicPage(name: "mainPage", install: true, uninstall: true) {
        if (isAuthenticated()) {
            section("Status") {
                if (state.loginBackoff) {
                    paragraph "<span style='color:var(--hubitat-validation-color, #d32f2f);'><b>Error:</b> ${loginRefusedText()}</span>"
                    href "loginPage", title: "Login to FGLair", description: "Only needed if the password changed"
                } else {
                    paragraph "<b>Connected</b> to FGLair (${settings.region ?: 'us'})"
                }
                if (state.tokenExpiry) {
                    String exp = new Date((long) state.tokenExpiry).format("yyyy-MM-dd HH:mm:ss", location.timeZone)
                    paragraph "Token expires: <b>${exp}</b>"
                }
            }
            section("Polling") {
                input "pollRate", "enum", title: "Poll interval (seconds)",
                      options: ["30", "60", "120", "300"], defaultValue: "60", submitOnChange: true
                input "sensedMinutes", "enum", title: "Wake sensed temps every (minutes)",
                      options: SENSED_MINUTES, defaultValue: "15"
                input "btnRefreshNow", "button", title: "Refresh now"
            }
            section("Devices") {
                if (state.childError) paragraph "<span style='color:var(--hubitat-validation-color, #d32f2f);'><b>Error:</b> ${state.childError}</span>"
                renderChildList()
                List<Map> orphans = (atomicState.orphanedDevices ?: []) as List<Map>
                if (orphans.size() > 0) {
                    paragraph "<span style='color:var(--hubitat-warning-color, #8a5a00)'><b>Orphaned devices (${orphans.size()}):</b></span>"
                    orphans.each { Map o ->
                        paragraph "<a href='/device/edit/${o.id}' target='_blank'>${htmlEsc(o.label)}</a> (${htmlEsc(o.dni)})"
                    }
                    href "confirmRemoveOrphansPage", title: "Remove orphaned devices",
                         description: "Review and confirm before anything is deleted"
                }
            }
            renderRoomControl()
            section {
                Map<String, Object> known = (atomicState.knownProperties ?: [:]) as Map<String, Object>
                href "discoveredPropertiesPage",
                     title: "Discovered properties (debug)",
                     description: known.isEmpty()
                        ? "No properties observed yet — wait for one poll cycle."
                        : "${known.size()} property name(s) observed — tap to view"
            }
            section("Actions") {
                href "confirmDisconnectPage", title: "Disconnect", description: "Review and confirm"
            }
        } else {
            section {
                if (state.authError) paragraph "<span style='color:var(--hubitat-validation-color, #d32f2f);'><b>Error:</b> ${state.authError}</span>"
                paragraph "Connect your FGLair account to get started."
                href "loginPage", title: "Login to FGLair", description: "Enter your FGLair credentials"
            }
        }
        section("Settings") {
            label title: "Assign a name", required: false
            input name: "region",      type: "enum", title: "Region", options: ["us", "eu"], defaultValue: "us"
            input name: "encryptSecrets", type: "bool", title: "Store the password and tokens encrypted", description: encryptSecretsHelp(), defaultValue: true
            input name: "txtEnable",   type: "bool", title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool", title: "Enable debug logging",           defaultValue: false, submitOnChange: true
            if (debugEnable) {
                input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
            }
        }
    }
}

Map loginPage() {
    dynamicPage(name: "loginPage", title: "FGLair Login", nextPage: "mainPage") {
        if (state.authError) {
            section { paragraph "<span style='color:var(--hubitat-validation-color, #d32f2f);'><b>Error:</b> ${state.authError}</span>" }
            state.remove("authError")
        }
        if (isAuthenticated() && !state.loginBackoff) {
            section { paragraph "<b>✓ Connected.</b> Click <b>Next</b> to return to the main page." }
            return
        }
        section("Credentials") {
            input "fglairEmail",    "text",     title: "Email",    required: true, submitOnChange: true
            input "fglairPassword", "password", title: hasSecret("password") ? "Password (stored, enter only to change it)" : "Password",
                  required: !hasSecret("password", "fglairPassword"), submitOnChange: true
            input "btnLogin",       "button",   title: "Login"
        }
    }
}

// --- Lifecycle ---

void installed()   { logDebug "installed"; state.version = CODE_VERSION; initialize() }
void updated() {
    logDebug "updated"
    unsubscribe()
    unschedule()
    // Tokens are issued per region; the other region's endpoints reject them.
    if (isAuthenticated() && state.sessionRegion && state.sessionRegion != currentRegion()) {
        logWarn "region changed to ${currentRegion()} — signed out"
        disconnect()
        state.authError = "Region changed. Log in again."
    }
    initialize()
    if (settings.debugEnable || settings.traceEnable) runIn(DEBUG_LOG_TIMEOUT, "logsOff")
}
void uninstalled() {
    logDebug "uninstalled"
    forgetSecrets()
}
void initialize()  {
    logDebug "initialize"
    checkVersion(false)
    migrateSensedSetting()
    // Also encrypts what 0.3.1 and earlier stored in plain text
    storeSecrets(SECRET_NAMES)
    // 0.3.0 keeps failure streaks with their start and reminder times.
    state.remove("consecutiveFetchFailures")
    state.remove("unitFailures")
    // Sessions from before 0.2.5 didn't record their region.
    if (isAuthenticated() && !state.sessionRegion) state.sessionRegion = currentRegion()
    if (isAuthenticated()) {
        scheduleTokenRefresh()
        schedulePolling()
    }
    subscribe(location, "systemStart", "systemStartHandler")
    initRoomControl()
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

// v0.2.0 replaced "wake every N polls" with a wake interval in minutes.
// sensedRefreshRate is an unused setting left by an earlier build.
private void migrateSensedSetting() {
    state.remove("lastSensedWakeMs")  // unused since the June build
    if (settings.sensedRefreshRate != null) app.removeSetting("sensedRefreshRate")
    if (settings.sensedPolls == null) return
    if (settings.sensedMinutes == null) app.updateSetting("sensedMinutes", [type: "enum", value: sensedMinutes()])
    app.removeSetting("sensedPolls")
    state.remove("pollCount")
}

// Converts a leftover sensedPolls setting to the nearest interval, never below 10 min.
private String sensedMinutes() {
    if (settings.sensedMinutes) return settings.sensedMinutes
    if (settings.sensedPolls == null) return "15"
    int rate = (settings.pollRate ?: "60") as int
    int mins = ((settings.sensedPolls as int) * rate).intdiv(60)
    return SENSED_MINUTES.min { Math.abs((it as int) - mins) }
}

void systemStartHandler(evt) {
    checkVersion()
    logInfo "systemStart — re-asserting schedules"
    if (isAuthenticated()) {
        scheduleTokenRefresh()
        schedulePolling()
        runIn(5, "fetchDevices")
    }
}

private void scheduleTokenRefresh() {
    if (!state.tokenExpiry) return
    long ms = ((long) state.tokenExpiry) - now() - TOKEN_REFRESH_BUFFER_MS
    int secs = Math.max(60, (int) ms.intdiv(1000L))
    logSched "scheduleTokenRefresh in ${secs}s"
    runIn(secs, "refreshToken")
}

// --- Buttons ---

void appButtonHandler(String btn) {
    logDebug "appButtonHandler(${btn})"
    checkVersion()
    switch (btn) {
        case "btnLogin":            signIn(); break
        case "btnRefreshNow":       fetchDevices(); break
        case "btnResetDiscovered":  resetDiscoveredProperties(); break
        default: logWarn "unhandled button: ${btn}"
    }
}

private void renderChildList() {
    List<ChildDeviceWrapper> kids = unitChildren()
    if (kids.size() == 0) { paragraph "No child devices yet."; return }
    paragraph "<b>Units (${kids.size()}):</b>"
    kids.each { ChildDeviceWrapper c ->
        paragraph "<a href='/device/edit/${c.id}' target='_blank'>${htmlEsc(c.label ?: c.name)}</a>"
    }
}

// --- Confirmation pages ---
// Each destructive action is an href to a confirm page, whose Confirm link carries
// a single-use token to the page that acts. A refresh or a stale link finds the
// token gone and does nothing.

Map confirmRemoveOrphansPage() {
    List<Map> orphans = (atomicState.orphanedDevices ?: []) as List<Map>
    dynamicPage(name: "confirmRemoveOrphansPage", title: "Remove orphaned devices?") {
        section(sectionClass: "fglair-confirm") {
            hideDoneButton()
            if (!orphans) {
                paragraph "No orphaned devices."
            } else {
                paragraph "These devices will be deleted. Rules and dashboards that use them stop working. This can't be undone."
                orphans.each { Map o -> paragraph "${htmlEsc(o.label)} (${htmlEsc(o.dni)})" }
                href "removeOrphansPage", title: "Delete ${orphans.size()} device(s)",
                     params: [token: issueConfirmToken("removeOrphans")]
            }
            href "mainPage", title: "Cancel"
        }
    }
}

Map removeOrphansPage(Map params) {
    String result = consumeConfirmToken("removeOrphans", params)
    if (result == "act") removeOrphans()
    dynamicPage(name: "removeOrphansPage", title: "Remove orphaned devices", nextPage: "mainPage") {
        section {
            paragraph result == "stale" ? "Nothing removed: this link was already used." : "Orphaned devices removed."
        }
    }
}

Map confirmDisconnectPage() {
    dynamicPage(name: "confirmDisconnectPage", title: "Disconnect from FGLair?") {
        section(sectionClass: "fglair-confirm") {
            hideDoneButton()
            paragraph "Polling stops and every unit shows offline until you log in again. The units' devices and your stored login are kept."
            href "disconnectPage", title: "Disconnect", params: [token: issueConfirmToken("disconnect")]
            href "mainPage", title: "Cancel"
        }
    }
}

Map disconnectPage(Map params) {
    String result = consumeConfirmToken("disconnect", params)
    if (result == "act") disconnect()
    dynamicPage(name: "disconnectPage", title: "Disconnect", nextPage: "mainPage") {
        section {
            paragraph result == "stale" ? "Nothing done: this link was already used." : "Disconnected."
        }
    }
}

private void hideDoneButton() {
    paragraph rawHtml: true, "<style>#formApp:has(.fglair-confirm) #fieldsetAppButtons button[value='Done'] { display:none !important; }</style>"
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

void removeOrphans() {
    List<Map> orphans = (atomicState.orphanedDevices ?: []) as List<Map>
    orphans.each { Map o ->
        try {
            deleteChildDevice((String) o.dni)  // safety-lint:ok delete-in-loop — behind confirmRemoveOrphansPage
            logCfg "removed orphan ${o.dni}"
        } catch (Exception e) {
            logError "remove orphan ${o.dni} failed: ${e.message}"
        }
    }
    atomicState.orphanedDevices = []
}

Map discoveredPropertiesPage() {
    dynamicPage(name: "discoveredPropertiesPage", title: "Discovered properties (debug)", nextPage: "mainPage") {
        Map<String, Object> known = (atomicState.knownProperties ?: [:]) as Map<String, Object>
        if (known.isEmpty()) {
            section { paragraph "No properties observed yet — wait for one poll cycle, then return here." }
            return
        }
        section {
            paragraph "<b>${known.size()} property name(s) observed.</b> Tap <b>Next</b> to return to the manager."
        }
        section("Properties") {
            known.keySet().sort().each { String name ->
                paragraph "<code>${htmlEsc(name)}</code>: ${htmlEsc(known[name])}"
            }
        }
        section {
            input "btnResetDiscovered", "button", title: "Reset discovered properties"
        }
    }
}

void resetDiscoveredProperties() {
    logCfg "resetting discovered properties"
    atomicState.knownProperties = [:]
}

private void schedulePolling() {
    int rate = (settings.pollRate ?: "60") as int
    Random rng = new Random()
    int offset = rng.nextInt(60)
    String cron = "${offset} */${Math.max(1, rate.intdiv(60))} * ? * *"
    if (rate < 60) {
        logSched "schedulePolling: ${rate}s loop"
        unschedule("pollTick")
        runIn(rate, "pollTick", [misfire: "ignore"])
    } else {
        logSched "schedulePolling: cron '${cron}'"
        unschedule("pollTick")
        schedule(cron, "pollTick")
    }
}

void pollTick() {
    logTrace "pollTick"
    int rate = (settings.pollRate ?: "60") as int
    // Re-arm first so an error below can't end the loop.
    if (rate < 60) {
        int jitter = -7 + new Random().nextInt(15)
        runIn(Math.max(15, rate + jitter), "pollTick", [misfire: "ignore"])
    }
    // Skip this poll after a push; updated() re-arms polling.
    if (state.version != CODE_VERSION) {
        checkVersion()
        return
    }
    if (loginBlocked()) {
        logSched "pollTick: waiting to sign in again — skipped"
    } else if (now() < ((state.cloudPausedUntil ?: 0L) as long)) {
        logSched "pollTick: FGLair asked to retry later — skipped"
    } else if (pollInFlight()) {
        logSched "pollTick: previous poll still running — skipped"
    } else {
        // Units due a wake are woken here; this poll's GET still reads the current
        // values and a later poll picks up the woken ones.
        wakeDueUnits()
        fetchDevices()
    }
}

private void wakeDueUnits() {
    long interval = ((sensedMinutes() as int) * 60_000L) - 5_000L  // slack for poll jitter
    unitChildren().findAll { sinceLastWake(it.deviceNetworkId) >= interval }
                  .sort { sinceLastWake(it.deviceNetworkId) }.reverse()
                  .take(MAX_WAKES_PER_TICK)
                  .each { ChildDeviceWrapper c -> wakeUnit(c.deviceNetworkId) }
}

private boolean wakeUnit(String dni) {
    if (!hasRequestRoom(2)) { logNet "wake ${dni}: ${requestsInFlight()} requests in flight — skipped"; return false }
    Map<String, Long> wakes = (atomicState.lastWakeAt ?: [:]) as Map<String, Long>
    wakes[dni] = now()
    atomicState.lastWakeAt = wakes
    sendWrite(dni, "refresh", 1, false)
    return true
}

private long sinceLastWake(String dni) {
    Long last = ((atomicState.lastWakeAt ?: [:]) as Map)[dni] as Long
    return last == null ? Long.MAX_VALUE : now() - last
}

private String dsnFromDni(String dni) {
    return dni?.startsWith(DNI_PREFIX_UNIT) ? dni.substring(DNI_PREFIX_UNIT.length()) : null
}

private List<ChildDeviceWrapper> unitChildren() {
    return getChildDevices().findAll { it.deviceNetworkId?.startsWith(DNI_PREFIX_UNIT) }
}

// --- Authentication ---
// The password and tokens are kept encrypted with the hub's key unless encryptSecrets is off, so
// the app's state and settings pages don't show them. A hub migration loses the key: turn
// encryption off before one, or log in again after it.

@Field static final Map<String, String> SECRET_NAMES = [accessToken: null, refreshToken: null, password: "fglairPassword"]

// A session is stored and something readable can carry it on: a refresh token, the password for a new
// sign-in, or an access token not yet expired. False while none can be decrypted; the session stays stored.
private boolean isAuthenticated() {
    if (!state.accessToken && !state.accessTokenEnc) return false
    if (hasSecret("refreshToken") || hasSecret("password", "fglairPassword")) return true
    return hasSecret("accessToken") && now() < ((state.tokenExpiry ?: 0L) as long)
}

private String accessToken()   { return readSecret("accessToken") }
private String refreshTokenValue() { return readSecret("refreshToken") }

private void forgetPassword() {
    writeSecret("password", null)
    app.removeSetting("fglairPassword")
}

private String currentRegion() { return (settings.region ?: "us") as String }

private Map<String, String> regionConfig() {
    return REGION[currentRegion()] ?: REGION.us
}

// Manual login (button). Automatic re-sign-in after a failed refresh goes
// through postSignIn(false) inside the refresh's in-flight window.
void signIn() {
    atomicState.authStartedAt = now()
    storeSecrets([password: "fglairPassword"])
    postSignIn(true)
}

private void postSignIn(boolean manual) {
    String email = settings.fglairEmail
    String password = readSecret("password", "fglairPassword")
    if (!email || !password) {
        atomicState.remove("authStartedAt")
        if (manual) state.authError = "Email and password required."
        else if (email && state.refreshTokenEnc && !refreshTokenValue()) sessionUnreadable()
        else haltAuth("Stored FGLair credentials are missing.")
        return
    }
    Map<String, String> rc = regionConfig()
    Map body = [
        user: [
            email: email,
            password: password,
            application: [app_id: rc.appId, app_secret: rc.appSecret]
        ]
    ]
    Map params = [
        uri: "${rc.userField}/users/sign_in.json",
        contentType: "application/json",
        requestContentType: "application/json",
        body: JsonOutput.toJson(body),
        timeout: HTTP_TIMEOUT
    ]
    logNet "signIn POST ${params.uri} (manual=${manual})"
    asyncRequest("POST", "signInCallback", params, [manual: manual])
}

void signInCallback(resp, data) {
    requestDone()
    atomicState.remove("authStartedAt")
    boolean manual = data?.manual as Boolean
    if (resp.hasError()) {
        int status = resp.getStatus()
        if (isTransientStatus(status)) {
            // Network failure or cloud outage: keep the tokens; the next poll tries again.
            noteRetryAfter(resp)
            if (manual) {
                logError "signIn ${httpError(resp)}"
                state.authError = "Sign-in failed: ${httpError(resp)}"
            } else {
                noteTransientFailure "re-sign-in ${httpError(resp)}"
            }
        } else {
            signInRejected(resp, status, manual)
        }
        return
    }
    if (resp.getStatus() != 200) {
        signInRejected(resp, resp.getStatus(), manual)
        return
    }
    Map parsed = parseTokens(resp, "signIn")
    if (parsed == null) {
        state.authError = "Sign-in response carried no session token."
        if (!manual) noteTransientFailure "re-sign-in: no session token in the response"
        return
    }
    storeTokens(parsed)
    logInfo "FGLair sign-in successful"
    if (manual) schedulePolling()
    afterAuth()
}

// FGLair also answers 401 to a good login for some minutes after too many of them, so a refusal
// isn't final: the password stays stored and automatic sign-ins are retried with a growing wait.
private void signInRejected(resp, int status, boolean manual) {
    if (manual) {
        logError "signIn ${httpError(resp)}"
        state.authError = "Sign-in failed (HTTP ${status}). Check email/password and region."
        return
    }
    int n = ((state.loginBackoff?.count ?: 0) as int) + 1
    long wait = Math.min(LOGIN_BACKOFF_MAX_MS, LOGIN_BACKOFF_MIN_MS * (1L << Math.min(n - 1, 10)))
    state.loginBackoff = [count: n, until: now() + wait, status: status]
    // Each round is one 401 and one refused sign-in; they must not add up to a halt.
    clearAuthRejects()
    discardPendingWrites()
    if (n == FAILURE_ERROR_THRESHOLD) logError loginRefusedText()
    else logWarn loginRefusedText()
    markUnitsOffline("FGLair refuses the login")
}

private boolean loginBlocked() {
    return now() < ((state.loginBackoff?.until ?: 0L) as long)
}

private String loginRefusedText() {
    Map b = state.loginBackoff as Map
    return "FGLair refused the login (HTTP ${b.status}, ${b.count} in a row). Next try after ${formatClock(b.until as long)}; if the password changed, log in from the manager page."
}

// Null when the body isn't JSON or has no access token.
private Map parseTokens(resp, String what) {
    try {
        def parsed = new JsonSlurper().parseText(resp.getData())
        if (parsed instanceof Map && ((Map) parsed).access_token) return (Map) parsed
        logError "${what}: response has no access token"
    } catch (Exception e) {
        logError "${what} JSON parse error: ${e.message}"
    }
    return null
}

private void storeTokens(Map parsed) {
    writeSecret("accessToken", parsed.access_token as String)
    writeSecret("refreshToken", parsed.refresh_token as String)
    long expiresInMs = ((parsed.expires_in ?: 3600L) as long) * 1000L
    state.tokenExpiry = now() + expiresInMs
    state.sessionRegion = currentRegion()
    state.remove("authError")
    state.remove("loginBackoff")
    scheduleTokenRefresh()
}

// Single-flight: callers that need a fresh token call this and return; afterAuth()
// re-runs the poll and flushes queued writes. Nothing retries on a timer, so a
// failed refresh waits for the next poll tick.
void refreshToken() {
    if (authInFlight()) { logNet "refreshToken: already in flight"; return }
    if (loginBlocked()) { logNet "refreshToken: waiting to sign in again"; return }
    atomicState.authStartedAt = now()
    String rt = refreshTokenValue()
    if (!rt) {
        logWarn "no refresh token — attempting full re-sign-in"
        postSignIn(false)
        return
    }
    logNet "refreshToken"
    Map<String, String> rc = regionConfig()
    Map body = [user: [refresh_token: rt]]
    Map params = [
        uri: "${rc.userField}/users/refresh_token.json",
        contentType: "application/json",
        requestContentType: "application/json",
        body: JsonOutput.toJson(body),
        timeout: HTTP_TIMEOUT
    ]
    asyncRequest("POST", "refreshTokenCallback", params, [:])
}

void refreshTokenCallback(resp, data) {
    requestDone()
    if (resp.hasError() && isTransientStatus(resp.getStatus())) {
        atomicState.remove("authStartedAt")
        noteRetryAfter(resp)
        noteTransientFailure "refreshToken ${httpError(resp)}"
        return
    }
    // A rejected refresh token, or an unexpected 2xx.
    if (resp.hasError() || resp.getStatus() != 200) {
        logWarn "refreshToken ${httpError(resp)} — falling back to re-sign-in"
        atomicState.authStartedAt = now()
        postSignIn(false)
        return
    }
    Map parsed = parseTokens(resp, "refreshToken")
    if (parsed == null) {
        atomicState.authStartedAt = now()
        postSignIn(false)
        return
    }
    atomicState.remove("authStartedAt")
    storeTokens(parsed)
    logInfo "FGLair token refreshed"
    afterAuth()
}

private boolean authInFlight() {
    Long started = atomicState.authStartedAt as Long
    return started != null && now() - started < AUTH_INFLIGHT_MS
}

private void afterAuth() {
    flushPendingWrites()
    runIn(2, "fetchDevices")
}

// Also true when the access token can't be read: a refresh replaces it, and no request goes out without one.
private boolean tokenNearExpiry() {
    if (!state.tokenExpiry || !accessToken()) return true
    return now() > ((long) state.tokenExpiry) - 60_000L
}

// A 401 on a token we just obtained means refreshing won't help. Count them so
// a rejected token can't drive a fetch -> 401 -> refresh -> fetch loop.
private void noteAuthReject(String what) {
    // Requests sent before the refresh started all fail with the same token.
    if (authInFlight()) { logNet "${what} HTTP 401 — refresh already in flight"; return }
    if (loginBlocked()) { logNet "${what} HTTP 401 — waiting to sign in again"; return }
    int n = ((atomicState.authRejects ?: 0) as int) + 1
    atomicState.authRejects = n
    if (n >= AUTH_REJECT_LIMIT) {
        haltAuth("FGLair rejected the session ${n} times in a row (last: ${what}).")
        return
    }
    logWarn "${what} HTTP 401 — refreshing token"
    refreshToken()
}

private void clearAuthRejects() {
    if (atomicState.authRejects) atomicState.authRejects = 0
}

// Stops polling and drops the session so the manager page shows the login link.
private void haltAuth(String reason) {
    logError "${reason} Polling stopped; log in again from the manager page."
    state.authError = reason
    clearSession()
    markUnitsOffline("signed out of FGLair")
}

// Neither the refresh token nor the password can be decrypted. FGLair refused nothing, so the session stays
// stored: systemStart resumes it if a reboot makes it readable. A decrypt that failed with an exception
// still counts as stored (hasSecret), and the next poll tries it again.
private void sessionUnreadable() {
    discardPendingWrites()
    if (isAuthenticated()) {
        noteTransientFailure "the stored FGLair login can't be read now"
        return
    }
    String reason = "The stored FGLair login can't be read, as after a hub restore."
    logError "${reason} Polling stopped; log in again from the manager page."
    state.authError = reason
    markUnitsOffline("FGLair login not readable")
    stopSessionJobs()
}

private void clearSession() {
    writeSecret("accessToken", null)
    writeSecret("refreshToken", null)
    state.remove("tokenExpiry")
    atomicState.remove("authStartedAt")
    atomicState.remove("authRejects")
    discardPendingWrites()
    state.remove("cloudStreak")
    state.remove("unitStreaks")
    state.remove("cloudRecoveryNote")
    state.remove("unitRecoveryNotes")
    state.remove("cloudPausedUntil")
    state.remove("sessionRegion")
    state.remove("loginBackoff")
    state.remove("unitReports")
    POLL.clear()
    stopSessionJobs()
}

// Only the session's own handlers; a pending logsOff must still run.
private void stopSessionJobs() {
    ["pollTick", "refreshToken", "fetchDevices", "fetchPropertiesDeferred"].each { unschedule(it) }
}

// --- Device discovery ---

private Map authHeader() { return ["Authorization": "auth_token ${accessToken()}"] }

void fetchDevices() {
    logNet "fetchDevices"
    checkVersion()
    if (!isAuthenticated()) { logNet "fetchDevices: not signed in"; return }
    if (loginBlocked()) { logNet "fetchDevices: waiting to sign in again"; return }
    // Wait for the running poll instead of stacking a second one on top of it.
    if (pollInFlight() || !hasRequestRoom(1)) {
        logSched "fetchDevices: poll or requests still in flight — retrying in 5 s"
        runIn(5, "fetchDevices")
        return
    }
    if (tokenNearExpiry()) {
        logNet "token near expiry — fetchDevices runs after the refresh"
        refreshToken()
        return
    }
    // Responses from an earlier poll that went idle are ignored. A timestamp
    // stays unique across code updates, which reset POLL.
    long gen = now()
    POLL.clear()
    POLL.gen = gen
    POLL.queue = []
    POLL.inFlight = 0
    POLL.lastActivity = gen
    Map<String, String> rc = regionConfig()
    Map params = [
        uri: "${rc.ads}/apiv1/devices.json",
        headers: authHeader(),
        contentType: "application/json",
        timeout: HTTP_TIMEOUT
    ]
    asyncRequest("GET", "fetchDevicesCallback", params, [gen: gen])
}

private boolean pollInFlight() {
    Long last = POLL.lastActivity as Long
    return last != null && now() - last < POLL_IDLE_MS
}

private boolean isCurrentPoll(Map data) {
    boolean current = data?.gen != null && POLL.gen != null && (data.gen as long) == (POLL.gen as long)
    if (current) POLL.lastActivity = now()
    return current
}

private boolean pollDrained() {
    return !POLL.queue && !POLL.inFlight
}

private void endPoll() {
    POLL.remove("lastActivity")
    POLL.remove("queue")
    POLL.remove("inFlight")
}

void fetchDevicesCallback(resp, data) {
    requestDone()
    if (!isCurrentPoll(data)) { logNet "fetchDevices: response from a superseded poll ignored"; return }
    try {
        handleDevicesResponse(resp)
    } finally {
        if (pollDrained()) endPoll()
    }
}

private void handleDevicesResponse(resp) {
    if (resp.hasError()) {
        int status = resp.getStatus()
        if (status == 401) {
            noteAuthReject("fetchDevices")
            return
        }
        noteRetryAfter(resp)
        noteTransientFailure "fetchDevices ${httpError(resp)}"
        if (!isTransientStatus(status)) logNet "fetchDevices response: ${bodyExcerpt(resp)}"
        return
    }
    if (resp.getStatus() != 200) {
        noteTransientFailure "fetchDevices ${httpError(resp)}"
        logNet "fetchDevices response: ${bodyExcerpt(resp)}"
        return
    }
    List parsed
    try {
        parsed = (List) new JsonSlurper().parseText(resp.getData())
    } catch (Exception e) {
        noteTransientFailure "fetchDevices JSON parse error: ${e.message}"
        return
    }
    clearTransientFailureStreak()
    clearAuthRejects()
    handleDeviceList(parsed)
}

private void handleDeviceList(List rawDevices) {
    // Ayla wraps each device under {"device": {...}}.
    List<Map> devices = rawDevices.collect { it instanceof Map ? ((Map) it).device : null }
                                  .findAll { it instanceof Map } as List<Map>
    if (devices.size() != state.lastDeviceCount) {
        logInfo "fetchDevices returned ${devices.size()} device(s)"
        state.lastDeviceCount = devices.size()
    } else {
        logNet "fetchDevices returned ${devices.size()} device(s)"
    }
    logTrace "raw device list: ${JsonOutput.toJson(devices)}"

    Set<String> liveDnis = [] as Set
    Map<String, String> unitNotes = (state.unitRecoveryNotes ?: [:]) as Map<String, String>
    String childError = null
    devices.each { Map d ->
        String dsn = d.dsn?.toString()
        if (!dsn) return
        // For MVP, accept all returned devices as Fujitsu indoor units. If multi-vendor
        // accounts surface later, filter on d.oem_model or d.product_name here.
        String dni = "${DNI_PREFIX_UNIT}${dsn}"
        liveDnis << dni
        ChildDeviceWrapper child = getChildDevice(dni)
        if (!child) {
            String label = d.product_name?.toString() ?: "Fujitsu Mini-Split ${dsn}"
            logCfg "creating child device ${dni} (${label})"
            try {
                child = addChildDevice("iamtrep", DRIVER_UNIT, dni,
                    [name: DRIVER_UNIT, label: label, isComponent: false])
            } catch (Exception e) {
                childError = "Could not create a device for ${label}: ${e.message}. Is the ${DRIVER_UNIT} driver installed?"
                logError childError
                return
            }
        }
        // Ayla reports "Online" / "Offline" for the unit's link to the cloud.
        String conn = d.connection_status?.toString()
        // A unit whose own property reads keep failing stays offline until one succeeds.
        boolean reachable = unitFailures(dsn) < FAILURE_ERROR_THRESHOLD
        if (conn) {
            if (!conn.equalsIgnoreCase("Online")) child.updateHealth("offline", "unit reports no cloud link (${conn})")
            else if (!reachable) child.updateHealth("offline", "property reads failing")
            else if (unitSilent(dsn)) child.updateHealth("offline", "unit stopped reporting to the cloud")
            else child.updateHealth("online", (unitNotes.remove(dsn) ?: state.cloudRecoveryNote ?: "reporting") as String)
        }
    }
    state.remove("cloudRecoveryNote")
    if (unitNotes) state.unitRecoveryNotes = unitNotes
    else state.remove("unitRecoveryNotes")
    if (childError) state.childError = childError
    else state.remove("childError")
    // An empty list is more likely a cloud glitch than every unit removed from the
    // account; flagging all units as orphans would let one click delete them all.
    if (devices) {
        computeOrphans(liveDnis)
        state.remove("emptyDeviceList")
    } else if (unitChildren() && !state.emptyDeviceList) {
        logWarn "FGLair returned no devices — orphan check skipped until it does"
        state.emptyDeviceList = true
    }

    // After ensuring children exist, fetch each DSN's properties and dispatch,
    // a few at a time so large accounts stay under the async-call cap.
    POLL.queue = devices.collect { it.dsn?.toString() }.findAll { it }
    MAX_PROPERTY_FETCHES.times { fetchNextQueued() }
}

private void fetchNextQueued() {
    List<String> queue = (POLL.queue ?: []) as List<String>
    if (!queue) return
    if (((POLL.inFlight ?: 0) as int) >= MAX_PROPERTY_FETCHES || !hasRequestRoom(1)) return
    String dsn = queue.remove(0)
    POLL.queue = queue
    if (sendPropertiesGet(dsn, POLL.gen as Long)) {
        POLL.inFlight = ((POLL.inFlight ?: 0) as int) + 1
        POLL.lastActivity = now()
    } else {
        // Token refresh started; afterAuth() re-polls every unit.
        POLL.remove("queue")
    }
}

// Plain GET — mirrors ayla-iot-unofficial's device.async_update(). No trigger
// write precedes it: v0.1.1 (refresh=1) and v0.1.2 (get_prop=1) wrote one before
// every GET and jammed the unit's per-DSN write queue. Sensed temps are woken
// separately and sparingly by wakeDueUnits() and refreshUnit().
void fetchProperties(String dsn) {
    if (!hasRequestRoom(2)) { logNet "fetchProperties(${dsn}): ${requestsInFlight()} requests in flight — next poll reads it"; return }
    sendPropertiesGet(dsn, null)
}

// gen ties a fetch to the poll that queued it; null for a single-unit refresh.
// Returns false when the GET was deferred behind a token refresh.
private boolean sendPropertiesGet(String dsn, Long gen) {
    // A deferred fetch is covered by afterAuth(), which re-polls every unit.
    if (tokenNearExpiry()) { refreshToken(); return false }
    Map<String, String> rc = regionConfig()
    Map params = [
        uri: "${rc.ads}/apiv1/dsns/${dsn}/properties.json",
        headers: authHeader(),
        contentType: "application/json",
        timeout: HTTP_TIMEOUT
    ]
    asyncRequest("GET", "fetchPropertiesCallback", params, [dsn: dsn, gen: gen])
    return true
}

void fetchPropertiesCallback(resp, data) {
    releaseRequest()  // the next read starts in finally, after a 401 has cleared the queue
    boolean queued = data?.gen != null
    if (queued) {
        if (!isCurrentPoll(data)) { logNet "fetchProperties(${data?.dsn}): response from a superseded poll ignored"; fetchNextQueued(); return }
        POLL.inFlight = Math.max(0, ((POLL.inFlight ?: 0) as int) - 1)
    }
    try {
        handlePropertiesResponse(resp, (String) data?.dsn)
    } finally {
        // A single-unit read frees a slot too, which a waiting poll read may need.
        fetchNextQueued()
        if (queued && pollDrained()) endPoll()
    }
}

private void handlePropertiesResponse(resp, String dsn) {
    if (resp.hasError() && resp.getStatus() == 401) {
        POLL.remove("queue")  // the rest would fail on the same token
        noteAuthReject("fetchProperties(${dsn})")
        return
    }
    if (resp.hasError() || resp.getStatus() != 200) {
        noteRetryAfter(resp)
        noteUnitFailure(dsn, "fetchProperties(${dsn}) ${httpError(resp)}")
        return
    }
    List parsed
    try { parsed = (List) new JsonSlurper().parseText(resp.getData()) }
    catch (Exception e) { noteUnitFailure(dsn, "fetchProperties(${dsn}) parse: ${e.message}"); return }
    clearTransientFailureStreak()
    clearUnitFailures(dsn)
    clearAuthRejects()

    Map<String, Object> props = [:]
    // Each property's data_updated_at: the unit moves it when it re-posts, even an unchanged value.
    Map<String, String> times = [:]
    String newestReport = null
    parsed.each { item ->
        def p = item instanceof Map ? ((Map) item).property : null
        if (p instanceof Map && p.name) {
            String pName = p.name.toString().toLowerCase()
            props[pName] = p.value
            if (isTimestamp(p.data_updated_at)) {
                String t = p.data_updated_at.toString()
                times[pName] = t
                // Our own writes stamp "input" properties too, so those don't show that the unit is alive.
                if ((p.direction == "output" || pName in UNIT_WRITTEN) && (newestReport == null || t > newestReport)) newestReport = t
            }
        }
    }
    if (parsed && !props) {
        noteUnitFailure(dsn, "fetchProperties(${dsn}): unrecognized response shape — keeping last state")
        return
    }
    noteUnitReport(dsn, newestReport)
    Map<String, Object> known = (atomicState.knownProperties ?: [:]) as Map<String, Object>
    Map<String, Object> merged = known + props
    if (merged != known) atomicState.knownProperties = merged
    Map stateMap = [
        opMode          : props["operation_mode"],
        fanSpeed        : props["fan_speed"],
        adjustTemp      : props["adjust_temperature"],
        displayTemp     : props["display_temperature"],
        outdoorTemp     : props["outdoor_temperature"],
        errorCode       : props["error_code"],
        opStatus        : props["op_status"],
        modelName       : props["model_name"],
        firmwareVersion : props["mcu_fw_version"],
        deviceName      : props["device_name"],
        commVersion     : props["comm_version"]
    ].collectEntries { k, v -> [(k): v?.toString() == NOT_AVAILABLE ? null : v] }
    // The same keys as above, for the polled values the child sends on a new report.
    stateMap.updatedAt = [
        opMode      : times["operation_mode"],
        fanSpeed    : times["fan_speed"],
        adjustTemp  : times["adjust_temperature"],
        displayTemp : times["display_temperature"],
        outdoorTemp : times["outdoor_temperature"],
        errorCode   : times["error_code"],
        opStatus    : times["op_status"]
    ].findAll { k, v -> v != null }
    logTrace "fetchProperties(${dsn}) -> ${stateMap}"
    ChildDeviceWrapper child = getChildDevice("${DNI_PREFIX_UNIT}${dsn}")
    // A child method that throws returns null here (the child logs it), so no try around the call.
    child?.updateState(stateMap)
}

// --- Silent units ---
// A working unit answers each wake by posting its readings again, which moves their update time.
// state.unitReports[dsn]: last (newest update time seen, ISO-8601 UTC, sorts as text), wakeAt (the
// first wake sent since then), answers (it has answered a wake before), silent.

// Only wakes the cloud accepted count, so a cloud outage doesn't make a unit look silent.
private void noteWakeAccepted(String dsn) {
    Map all = new LinkedHashMap((state.unitReports ?: [:]) as Map)
    Map r = (all[dsn] ?: [:]) as Map
    if (r.wakeAt) return
    all[dsn] = r + [wakeAt: now()]
    state.unitReports = all
}

// The cloud gives the text "null" for a property never reported, which sorts after any date.
private static boolean isTimestamp(Object v) {
    return v != null && v.toString() ==~ /\d{4}-\d\d-\d\dT.*/
}

private void noteUnitReport(String dsn, String newest) {
    Map all = new LinkedHashMap((state.unitReports ?: [:]) as Map)
    Map r = (all[dsn] ?: [:]) as Map
    if (r.last != null && !isTimestamp(r.last)) r = [:]  // 0.6.0 could store "null"
    Map updated = r
    if (newest && (r.last == null || newest > (r.last as String))) {
        updated = [last: newest, answers: (r.answers || (r.last != null && r.wakeAt != null)) as boolean]
    } else if (r.answers && r.wakeAt && !r.silent
               && now() - (r.wakeAt as long) >= (sensedMinutes() as int) * 60_000L * SILENT_WAKES) {
        updated = r + [silent: true]
    }
    if (updated == r) return
    all[dsn] = updated
    state.unitReports = all
}

private boolean unitSilent(String dsn) {
    return (((state.unitReports ?: [:]) as Map)[dsn] as Map)?.silent ? true : false
}

// Child refresh(): mirrors the lib's refresh_sensed_temp() — wake the sensors,
// then read once they have reported. Wakes are rate-limited per unit; within
// the limit this is a plain read.
void refreshUnit(String dni) {
    checkVersion()
    String dsn = dsnFromDni(dni)
    if (!dsn) return
    if (sinceLastWake(dni) >= MANUAL_WAKE_MIN_MS && wakeUnit(dni)) {
        runIn(MANUAL_WAKE_READ_DELAY, "fetchPropertiesDeferred", [data: [dsn: dsn], overwrite: false])
        return
    }
    logDebug "refreshUnit(${dsn}): reading only"
    fetchProperties(dsn)
}

void fetchPropertiesDeferred(Map data) { fetchProperties((String) data.dsn) }

// --- Write commands ---

void sendCommand(String dni, String propertyName, def value) {
    checkVersion()
    sendWrite(dni, propertyName, value, true)
}

// report=false for the manager's own writes (sensor wakes): the child didn't ask
// for them, so their outcome stays out of its commandStatus.
private void sendWrite(String dni, String propertyName, def value, boolean report) {
    String dsn = dsnFromDni(dni)
    if (!dsn) { logError "sendCommand: invalid dni ${dni}"; return }
    Map w = [dsn: dsn, name: propertyName, value: value, retried: false, report: report]
    if (!isAuthenticated()) {
        logWarn "sendCommand(${propertyName}): not signed in — dropped"
        reportWrite(w, false)
        return
    }
    if (loginBlocked()) {
        logWarn "sendCommand(${propertyName}): FGLair refuses the login — dropped"
        reportWrite(w, false)
        return
    }
    // While a refresh runs the current token may be the one just rejected.
    if (tokenNearExpiry() || authInFlight()) {
        queuePendingWrite(w)
        refreshToken()
        return
    }
    writeDatapoint(w)
}

// Writes waiting on a token refresh, flushed in order by afterAuth(). A newer
// write to the same property replaces the queued one.
private void queuePendingWrite(Map w) {
    List<Map> pending = ((atomicState.pendingWrites ?: []) as List<Map>).findAll {
        !(it.dsn == w.dsn && it.name == w.name)
    }
    pending << (w + [at: now()])
    atomicState.pendingWrites = pending
    logDebug "queued ${w.name}=${w.value} until token refresh (${pending.size()} pending)"
}

private void flushPendingWrites() {
    List<Map> pending = (atomicState.pendingWrites ?: []) as List<Map>
    if (!pending) return
    atomicState.pendingWrites = []
    logDebug "flushing ${pending.size()} queued write(s)"
    pending.each { Map w ->
        if (w.at == null || now() - (w.at as long) > PENDING_WRITE_MAX_MS) {
            logWarn "writeDatapoint(${w.name}): queued too long behind the token refresh — dropped"
            reportWrite(w, false)
        } else {
            writeDatapoint(w)
        }
    }
}

// Writes still queued when the session ends are reported failed, never sent.
private void discardPendingWrites() {
    List<Map> pending = (atomicState.pendingWrites ?: []) as List<Map>
    atomicState.remove("pendingWrites")
    if (!pending) return
    logWarn "discarding ${pending.size()} queued write(s)"
    pending.each { Map w -> reportWrite(w, false) }
}

private void writeDatapoint(Map w) {
    String propertyName = w.name
    if (!hasRequestRoom(1)) {
        logWarn "writeDatapoint(${propertyName}): ${requestsInFlight()} requests in flight — dropped"
        reportWrite(w, false)
        return
    }
    Map<String, String> rc = regionConfig()
    Map body = [datapoint: [value: w.value]]
    Map params = [
        uri: "${rc.ads}/apiv1/dsns/${w.dsn}/properties/${propertyName}/datapoints.json",
        headers: authHeader(),
        contentType: "application/json",
        requestContentType: "application/json",
        body: JsonOutput.toJson(body),
        timeout: HTTP_TIMEOUT
    ]
    logDebug "writeDatapoint dsn=${w.dsn} ${propertyName}=${w.value}"
    asyncRequest("POST", "writeDatapointCallback", params,
                 [dsn: w.dsn, name: propertyName, value: w.value, retried: w.retried, report: w.report])
}

// Failed writes are not retried: a write the unit can't honor jams the per-DSN
// queue. The child reports the failure and the next poll restores true state.
void writeDatapointCallback(resp, data) {
    requestDone()
    Map w = (data ?: [:]) as Map
    String name = w.name
    if (resp.hasError() && resp.getStatus() == 401) {
        if (w.retried) {
            logError "writeDatapoint(${name}) HTTP 401 after token refresh — dropped"
            reportWrite(w, false)
            return
        }
        queuePendingWrite(w + [retried: true])
        noteAuthReject("writeDatapoint(${name})")
        return
    }
    int status = resp.getStatus()
    if (resp.hasError() || (status != 200 && status != 201)) {
        if (isTransientStatus(status)) {
            logWarn "writeDatapoint(${name}) ${httpError(resp)}"
        } else {
            logError "writeDatapoint(${name}) ${httpError(resp)}"
            logNet "writeDatapoint(${name}) response: ${bodyExcerpt(resp)}"
        }
        reportWrite(w, false)
        return
    }
    clearAuthRejects()
    logNet "writeDatapoint(${name}) ok"
    if (name == "refresh") noteWakeAccepted((String) w.dsn)
    reportWrite(w, true)
}

// Every async call goes through here so all paths share one count against ASYNC_CAP.
// Each callback calls requestDone() first; callbacks always fire, at the latest on timeout.
private void asyncRequest(String method, String callback, Map params, Map data) {
    REQ.inFlight = requestsInFlight() + 1
    REQ.lastActivity = now()
    try {
        if (method == "GET") asynchttpGet(callback, params, data)
        else asynchttpPost(callback, params, data)
    } catch (Exception e) {
        releaseRequest()
        throw e
    }
}

// Every request times out after HTTP_TIMEOUT, so after POLL_IDLE_MS with no
// request sent or answered nothing can still be in flight; the count resets
// in case a callback was lost.
private int requestsInFlight() {
    Long last = REQ.lastActivity as Long
    if (last == null || now() - last >= POLL_IDLE_MS) REQ.inFlight = 0
    return (REQ.inFlight ?: 0) as int
}

private boolean hasRequestRoom(int reserve) { return requestsInFlight() < ASYNC_CAP - reserve }

private void releaseRequest() {
    REQ.inFlight = Math.max(0, requestsInFlight() - 1)
    REQ.lastActivity = now()
}

// A freed slot may unblock poll reads that were waiting on other requests.
private void requestDone() {
    releaseRequest()
    fetchNextQueued()
}

// Writes from before report existed carry no flag and are reported.
private void reportWrite(Map w, boolean ok) {
    if (w.report == false) return
    getChildDevice("${DNI_PREFIX_UNIT}${w.dsn}")?.commandResult((String) w.name, ok)
}

private void computeOrphans(Set<String> liveDnis) {
    List<Map> orphans = []
    getChildDevices().each { ChildDeviceWrapper c ->
        String dni = c.deviceNetworkId
        if (dni?.startsWith(DNI_PREFIX_UNIT) && !(dni in liveDnis)) {
            orphans << [id: c.id, label: c.label ?: c.name, dni: dni]
        }
    }
    atomicState.orphanedDevices = orphans
    if (orphans.size() > 0) logWarn "${orphans.size()} orphaned device(s) detected"
}

void disconnect() {
    logInfo "disconnecting"
    clearSession()
    forgetPassword()
    markUnitsOffline("disconnected from FGLair")
}

// hasError() is true for every non-2xx status, so callbacks check it first and then read
// getStatus() to tell an outage from a rejection. Timeouts and connection failures carry
// no real HTTP status (408, or below 100).
private boolean isTransientStatus(int status) {
    return status < 100 || status == 408 || status == 429 || status >= 500
}

// getErrorMessage() and getErrorData() throw on a success, getData() on an error.
private String httpError(resp) {
    return resp.hasError() ? "HTTP ${resp.getStatus()}: ${resp.getErrorMessage()}" : "HTTP ${resp.getStatus()}"
}

private String bodyExcerpt(resp) {
    String body
    try { body = (resp.hasError() ? resp.getErrorData() : resp.getData())?.toString() ?: "" }
    catch (Exception e) { return "" }
    return body.length() > LOG_BODY_MAX ? body.take(LOG_BODY_MAX) + "…" : body
}

void logsOff() {
    checkVersion()
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

// Cloud-level failures (auth, device list). Per-unit property reads use noteUnitFailure().
private void noteTransientFailure(String msg) {
    Map streak = streakFailed((state.cloudStreak ?: [:]) as Map, "FGLair cloud", msg)
    state.cloudStreak = streak
    if ((streak.count as int) == FAILURE_ERROR_THRESHOLD) markUnitsOffline("FGLair cloud unreachable")
}

// The cloud can't be reached, so unit state is unknown. The next successful
// device list restores health from connection_status.
private void markUnitsOffline(String reason) {
    unitChildren().each { it.updateHealth("offline", reason) }
}

// A recovery line waits in state until the next device list sets health from it.
private void clearTransientFailureStreak() {
    if (!state.cloudStreak) return
    String recovery = streakRecovered(state.cloudStreak as Map, "FGLair cloud")
    if (recovery) state.cloudRecoveryNote = recovery
    state.remove("cloudStreak")
}

// A unit whose property reads keep failing is marked offline on its own,
// without counting against the cloud streak.
private void noteUnitFailure(String dsn, String msg) {
    Map<String, Map> streaks = (state.unitStreaks ?: [:]) as Map<String, Map>
    Map streak = streakFailed((streaks[dsn] ?: [:]) as Map, unitName(dsn), msg)
    streaks[dsn] = streak
    state.unitStreaks = streaks
    if ((streak.count as int) == FAILURE_ERROR_THRESHOLD) {
        getChildDevice("${DNI_PREFIX_UNIT}${dsn}")?.updateHealth("offline", "property reads failing")
    }
}

private int unitFailures(String dsn) {
    return ((((state.unitStreaks ?: [:]) as Map)[dsn] as Map)?.count ?: 0) as int
}

private void clearUnitFailures(String dsn) {
    Map<String, Map> streaks = (state.unitStreaks ?: [:]) as Map<String, Map>
    if (!streaks.containsKey(dsn)) return
    String recovery = streakRecovered(streaks[dsn], unitName(dsn))
    streaks.remove(dsn)
    state.unitStreaks = streaks
    if (recovery) {
        Map<String, String> notes = (state.unitRecoveryNotes ?: [:]) as Map<String, String>
        notes[dsn] = recovery
        state.unitRecoveryNotes = notes
    }
    // Health comes back with the next device list, which carries the unit's own link state.
}

private String unitName(String dsn) {
    return getChildDevice("${DNI_PREFIX_UNIT}${dsn}")?.displayName ?: "unit ${dsn}"
}

// Logs one failure of a streak and returns the updated streak [count, since, reminded]:
// warn below FAILURE_ERROR_THRESHOLD, one error at it, then a warn every OUTAGE_REMINDER_MS.
private Map streakFailed(Map streak, String what, String msg) {
    long t = now()
    int n = ((streak.count ?: 0) as int) + 1
    long since = (streak.since ?: t) as long
    Map updated = [count: n, since: since, reminded: streak.reminded]
    if (n < FAILURE_ERROR_THRESHOLD) {
        logWarn "${msg} (failure ${n}/${FAILURE_ERROR_THRESHOLD})"
    } else if (n == FAILURE_ERROR_THRESHOLD) {
        logError "${what} unreachable since ${formatClock(since)}: ${msg}"
        updated.reminded = t
    } else if (t - ((streak.reminded ?: 0L) as long) >= OUTAGE_REMINDER_MS) {
        logWarn "${what} still unreachable after ${formatDuration(t - since)} (${n} failures): ${msg}"
        updated.reminded = t
    } else {
        logDebug "${msg} (failure ${n})"
    }
    return updated
}

// Returns the recovery line when the streak had reached the threshold, else null.
private String streakRecovered(Map streak, String what) {
    int n = (streak.count ?: 0) as int
    if (n >= FAILURE_ERROR_THRESHOLD) {
        String recovery = "${what} back after ${formatDuration(now() - (streak.since as long))} (${n} failures)"
        logInfo recovery
        return recovery
    }
    if (n > 0) logDebug "${what} recovered after ${n} failure(s)"
    return null
}

// Honors a Retry-After in seconds by skipping polls until then.
private void noteRetryAfter(resp) {
    Long secs = null
    try {
        String v = resp.getHeaders()?.find { k, val -> (k as String)?.equalsIgnoreCase("Retry-After") }?.value as String
        if (v?.trim()?.isLong()) secs = v.trim().toLong()
    } catch (Exception e) {
        return
    }
    if (secs == null || secs <= 0) return
    long ms = Math.min(secs * 1000L, RETRY_AFTER_MAX_MS)
    state.cloudPausedUntil = now() + ms
    logWarn "FGLair asked to retry after ${secs} s; polling paused until ${formatClock(now() + ms)}"
}

private String formatClock(long t) {
    return new Date(t).format("yyyy-MM-dd HH:mm", location.timeZone)
}

private static String htmlEsc(Object v) {
    if (v == null) return ""
    return v.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}

private static String formatDuration(long ms) {
    long minutes = ms.intdiv(60000L)
    if (minutes < 60) return "${minutes} min"
    return "${minutes.intdiv(60L)} h ${minutes % 60} min"
}

// --- Room control ---
// Outer loop on room sensors: PI on the room error plus an outdoor term, after Versatile
// Thermostat's over_climate self-regulation. It picks the bias the child adds to the room
// target to get the unit's setpoint; the unit's own loop stays the inner one. All in °C.
// No derivative: room sensors step coarsely and report irregularly.

@Field static final Map CONTROL_DEFAULTS = [
    b0: 2.0,               // bias with no error: the fixed offset this replaces
    kp: 0.3,
    ki: 0.3,               // per °C·h
    iMax: 1.5,             // limit on ki·I (anti-windup)
    ke: 0.03,              // per °C of target minus outdoor
    biasMin: -1.0, biasMax: 5.0,
    writeThreshold: 0.35,  // raw bias must be this far from the written one
    minWriteMs: 900_000L,  // one write per sensor wake at most
    maxStep: 1.0,          // largest change per write
    maxDtH: 0.25           // longest interval the integral accumulates over
]

// One controller step. Pure: no hub calls, so the offline test and replays run it as is.
//   st:  [integral, lastAt, lastBias (written), lastWriteAt, target, coast]; empty on the first step
//   inp: [now (ms), active, target, room (null = stale), outdoor (null = none)]
//   p:   CONTROL_DEFAULTS or overrides
// Returns [state, bias (raw, null when frozen), write (bias to send, or null), e, reason].
// Inactive (wrong mode, offline, a recent manual write) freezes everything. A stale room
// falls back to b0 and drops the integral, so recovery starts clean.
Map controlStep(Map st, Map inp, Map p) {
    Map s = new LinkedHashMap(st ?: [:])
    long t = inp.now as long
    if (!inp.active) {
        s.lastAt = t
        return [state: s, bias: null, write: null, e: null, reason: "frozen"]
    }
    double written = s.lastBias != null ? (s.lastBias as double) : (p.b0 as double)
    double target = inp.target as double
    double raw
    Double e = null
    String reason
    if (inp.room == null) {
        s.integral = 0d
        raw = p.b0 as double
        reason = "fallback"
    } else {
        e = target - (inp.room as double)
        double dtH = s.lastAt != null ? Math.min((t - (s.lastAt as long)) / 3_600_000d, p.maxDtH as double) : 0d
        double integral = (s.integral ?: 0d) as double
        // A lowered target leaves the room above it for hours. That is a setback, not an error:
        // hold the integral until the room first reaches the new target, or the night unwinds
        // what the day learned about the unit's sensor.
        if (s.target != null && target < (s.target as double)) s.coast = true
        if (s.coast && e >= 0) s.coast = false
        if (!s.coast) {
            if (e * integral < 0) integral /= 2
            integral += e * dtH
        }
        double ki = p.ki as double
        if (ki > 0) {
            double lim = (p.iMax as double) / ki
            integral = Math.max(-lim, Math.min(lim, integral))
        }
        s.integral = integral
        double ext = inp.outdoor != null ? (p.ke as double) * (target - (inp.outdoor as double)) : 0d
        raw = (p.b0 as double) + (p.kp as double) * e + ki * integral + ext
        raw = Math.max(p.biasMin as double, Math.min(p.biasMax as double, raw))
        reason = s.coast ? "coast" : "control"
    }
    s.target = target
    s.lastAt = t
    double step = Math.max(-(p.maxStep as double), Math.min(p.maxStep as double, Math.round(raw * 2) / 2d - written))
    double q = written + step
    boolean due = s.lastWriteAt == null || t - (s.lastWriteAt as long) >= (p.minWriteMs as long)
    Double write = null
    if (q != written && Math.abs(raw - written) >= (p.writeThreshold as double) && due) {
        write = q
        s.lastBias = q
        s.lastWriteAt = t
    }
    return [state: s, bias: raw, write: write, e: e, reason: reason]
}

// Room control: settings, schedule and the hub side of each step.

private void renderRoomControl() {
    List<ChildDeviceWrapper> units = unitChildren()
    if (!units) return
    section("Room control (heat)") {
        paragraph "Regulates a unit on room sensors instead of its own: every 5 minutes the unit's heat setpoint is set to the room target plus a bias the controller adjusts. Replaces the device's fixed heat offset while on."
        units.each { ChildDeviceWrapper c ->
            String k = "rc${c.id}"
            input "${k}Enable", "bool", title: "<b>${c.displayName}</b>: control on room sensors", defaultValue: false, submitOnChange: true
            if (!settings["${k}Enable"]) return
            input "${k}Rooms", "capability.temperatureMeasurement", title: "Room sensors", multiple: true, required: true
            input "${k}Combine", "enum", title: "Combine room sensors", options: ["median": "Median", "avg": "Average", "min": "Coldest"], defaultValue: "median"
            input "${k}Outdoor", "capability.temperatureMeasurement", title: "Outdoor sensor (optional; not the unit's own)", required: false
            input "${k}StaleMin", "number", title: "A sensor is stale after (minutes without activity)", defaultValue: 120, range: "10..1440"
            input "${k}Tuning", "bool", title: "Show tuning", defaultValue: false, submitOnChange: true
            if (settings["${k}Tuning"]) {
                input "${k}B0", "decimal", title: "Base bias (°C): the fixed offset it starts from", defaultValue: CONTROL_DEFAULTS.b0
                input "${k}Kp", "decimal", title: "Proportional gain (per °C)", defaultValue: CONTROL_DEFAULTS.kp
                input "${k}Ki", "decimal", title: "Integral gain (per °C·h)", defaultValue: CONTROL_DEFAULTS.ki
                input "${k}Ke", "decimal", title: "Outdoor gain (per °C of target minus outdoor)", defaultValue: CONTROL_DEFAULTS.ke
            }
            Map st = ((state.roomControl ?: [:]) as Map)[k] as Map
            if (st?.lastBias != null) {
                String at = st.lastWriteAt ? formatClock(st.lastWriteAt as long) : "start"
                paragraph "Bias ${st.lastBias} °C (since ${at}), integral ${String.format('%.2f', (st.integral ?: 0) as double)} °C·h${st.coast ? ', coasting after a setback' : ''}"
            }
        }
    }
}

private void initRoomControl() {
    Map all = new LinkedHashMap((state.roomControl ?: [:]) as Map)
    unitChildren().each { ChildDeviceWrapper c ->
        String k = "rc${c.id}"
        if (!settings["${k}Enable"] && all.containsKey(k)) {
            all.remove(k)
            c.clearControlBias()
            logCfg "${c.displayName}: room control off"
        }
    }
    state.roomControl = all
    if (unitChildren().any { settings["rc${it.id}Enable"] }) {
        runEvery5Minutes("roomControlTick")
        runIn(5, "roomControlTick")
    }
}

private Map controlParams(String k) {
    Map p = new LinkedHashMap(CONTROL_DEFAULTS)
    [b0: "B0", kp: "Kp", ki: "Ki", ke: "Ke"].each { String key, String suffix ->
        def v = settings["${k}${suffix}"]
        if (v != null) p[key] = v as double
    }
    return p
}

private Double toC(def v) {
    if (v == null) return null
    double d = v as double
    return location.temperatureScale == "F" ? (d - 32) * 5 / 9 : d
}

private BigDecimal fromC(double c) {
    double v = location.temperatureScale == "F" ? c * 9 / 5 + 32 : c
    return new BigDecimal(v).setScale(1, java.math.RoundingMode.HALF_UP)
}

// Median by default: one sensor in the sun or by a door doesn't move it.
private static Double combineTemps(List<Double> temps, String how) {
    if (!temps) return null
    if (how == "min") return temps.min()
    if (how == "avg") return temps.sum() / temps.size()
    List<Double> s = temps.sort(false)
    int n = s.size()
    return n % 2 ? s[n.intdiv(2)] : (s[n.intdiv(2) - 1] + s[n.intdiv(2)]) / 2
}

// A sensor counts when it has been active within the stale limit and reports a temperature.
private Double freshTemp(def dev, long staleMs) {
    Date last = dev?.getLastActivity()
    if (last == null || now() - last.time > staleMs) return null
    return toC(dev.currentValue("temperature"))
}

// Asked by a unit's driver after a driver swap cleared its state: the bias last written for it,
// or null when room control is off for that unit.
BigDecimal controlBiasFor(String dni) {
    ChildDeviceWrapper c = getChildDevice(dni)
    if (!c) return null
    String k = "rc${c.id}"
    if (!settings["${k}Enable"]) return null
    Object last = ((state.roomControl ?: [:]) as Map)[k]?.lastBias
    return last == null ? null : new BigDecimal(last as double).setScale(1, java.math.RoundingMode.HALF_UP)
}

void roomControlTick() {
    Map all = new LinkedHashMap((state.roomControl ?: [:]) as Map)
    unitChildren().each { ChildDeviceWrapper c ->
        String k = "rc${c.id}"
        if (!settings["${k}Enable"]) return
        long staleMs = ((settings["${k}StaleMin"] ?: 120) as long) * 60_000L
        List<Double> temps = (settings["${k}Rooms"] ?: []).collect { freshTemp(it, staleMs) }.findAll { it != null }
        Double room = combineTemps(temps, (settings["${k}Combine"] ?: "median") as String)
        Double outdoor = settings["${k}Outdoor"] ? freshTemp(settings["${k}Outdoor"], staleMs) : null
        Double target = toC(c.currentValue("heatingSetpoint"))
        boolean active = c.currentValue("thermostatMode") == "heat" && c.currentValue("healthStatus") != "offline" && target != null
        Map p = controlParams(k)
        Map st = (all[k] ?: [:]) as Map
        if (st.lastBias == null) {
            // First step: start from the base bias, so switching on changes nothing at first.
            st = st + [lastBias: p.b0 as double]
            c.setControlBias(new BigDecimal(p.b0 as double).setScale(1, java.math.RoundingMode.HALF_UP))
            logCfg "${c.displayName}: room control on, bias ${p.b0}°C"
        }
        Map r = controlStep(st, [now: now(), active: active, target: target, room: room, outdoor: outdoor], p)
        all[k] = r.state
        if (room != null) c.setRoomTemperature(fromC(room))
        String line = "${c.displayName}: ${r.reason}, room ${room != null ? String.format('%.2f', room) : 'stale'}, target ${target}, " +
            "outdoor ${outdoor != null ? String.format('%.1f', outdoor) : '-'}, e ${r.e != null ? String.format('%+.2f', r.e) : '-'}, " +
            "I ${String.format('%.2f', (r.state.integral ?: 0) as double)}, bias ${r.bias != null ? String.format('%.2f', r.bias) : '-'}"
        if (r.write != null) {
            logCmd "${line} → writing bias ${r.write}°C (unit setpoint ${target + (r.write as double)}°C)"
            c.setControlBias(new BigDecimal(r.write as double).setScale(1, java.math.RoundingMode.HALF_UP))
        } else {
            logDebug line
        }
        if (r.reason == "fallback" && st.reason != "fallback") logWarn "${c.displayName}: every room sensor is stale; bias back to ${p.b0}°C"
        all[k].reason = r.reason
    }
    state.roomControl = all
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
