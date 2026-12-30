// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/**
 * Log Monitor Bridge — WebSocket Bridge Driver
 *
 * Connects to the hub's logsocket and forwards the log entries its parent app (Log Monitor)
 * can use via parent.processLogEntry(). A transport bridge: parse() only counts, drops frames
 * no filter wants (a substring check) and queues the rest; drain() does the JSON work once a
 * second, a bounded batch at a time.
 *
 * Why: /logsocket is one stream shared by every client, and a client that reads slowly
 * stalls it for all of them. parse() must therefore return at once.
 */

import groovy.json.JsonSlurper
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

@Field static final String CODE_VERSION = "1.1.2"
@Field static final int STARTUP_DELAY_SECS = 60
// Set by disconnect() so the socket-closed callback doesn't reconnect. Not atomicState: in a
// driver, a state write-back at method exit overwrites atomicState keys written after the
// method's first state access. False (the default) after a reboot is correct.
@Field static final ConcurrentHashMap<String, Boolean> INTENTIONAL_DISCONNECT = new ConcurrentHashMap<>()
// When this driver last closed its own socket, keyed by device id. The close callback can arrive
// after connect() has cleared INTENTIONAL_DISCONNECT; treated as a drop, it schedules a connect
// that closes the new socket, whose callback schedules another, and so on (seen for hours).
@Field static final ConcurrentHashMap<String, Long> OWN_CLOSE_AT = new ConcurrentHashMap<>()
@Field static final long OWN_CLOSE_WINDOW_MS = 5000L
// Keyed by device id: @Field static is shared by every bridge device of this type.
// Frame accounting, by device id: received = notWatched + queueDropped + queueCleared + noType + ownDevice
// + passed + parseFailed + the frames still queued (or in the drain's hands). cut: messages cut to MAX_LINE_CHARS,
// a note beside the balance, not a part of it. Longs, merged (the sandbox refuses AtomicLong). Never in
// state: a driver method that touches state saves the whole store when it ends, over what other executions
// wrote meanwhile. The parent saves them once a minute and hands them back after
// a restart (savedFrameCounts).
@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, Long>> FRAME_COUNTS = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, Long> FRAME_COUNTS_SINCE = new ConcurrentHashMap<>()
// Reset only once a connection has stayed open STABLE_SECS: a hub that closes right after the
// handshake (a secured hub refusing an unauthenticated logsocket) must still back off.
@Field static final ConcurrentHashMap<String, AtomicInteger> RECONNECT_ATTEMPTS = new ConcurrentHashMap<>()
@Field static final int STABLE_SECS = 30
@Field static final long QUICK_CLOSE_MS = 2000L   // a hub close this soon after open: likely auth
// Time of the last message received, keyed by device id. A socket can stay "open" and deliver
// nothing (seen for 36 h on a remote bridge), so a long silence triggers a reconnect.
@Field static final ConcurrentHashMap<String, Long> LAST_MESSAGE = new ConcurrentHashMap<>()
@Field static final int DEFAULT_SILENCE_MINS = 30
// A rejected login won't heal on its own, but can be fixed on either hub: retried hourly, not every 5 min,
// and reported (log warning, parent notification) when it starts, once a day while it lasts, and when it ends.
@Field static final int REJECT_RETRY_SECS = 3600
@Field static final long REJECT_REMIND_MS = 86400000L
// Frames waiting for drain(), keyed by device id, and their count (ConcurrentLinkedQueue.size()
// walks the list, so parse() keeps its own counter).
@Field static final ConcurrentHashMap<String, ConcurrentLinkedQueue<String>> FRAMES = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, AtomicInteger> FRAMES_QUEUED = new ConcurrentHashMap<>()
// Frames dropped because the queue was full, keyed by device id.
// "type/level" pairs the parent's filters want from this bridge, keyed by device id. Absent
// (after a push or reboot) means keep every frame until drain() has fetched it from the parent.
@Field static final ConcurrentHashMap<String, Set<String>> WANTED = new ConcurrentHashMap<>()
// When the queue first stood at the cap without leaving it, keyed by device id.
@Field static final ConcurrentHashMap<String, Long> FULL_SINCE = new ConcurrentHashMap<>()
// When drain() last ran, so the periodic check can restart a chain that died.
@Field static final ConcurrentHashMap<String, Long> DRAIN_LAST = new ConcurrentHashMap<>()
// The last "status: closing" seen, keyed by device id, to confirm disconnect() closed the socket.
@Field static final ConcurrentHashMap<String, Long> CLOSING_SEEN = new ConcurrentHashMap<>()
// Gaps in the log stream since the hub or the code started, per device id: [gaps:, downMs:, downSince:].
// Lines the hub logs during a gap never reach the bridge; the parent shows these on its main page.
@Field static final ConcurrentHashMap<String, Map> GAPS = new ConcurrentHashMap<>()
// Device ids whose code version has been checked since the last push: parse() runs per frame and
// reading state there costs a deserialization.
@Field static final ConcurrentHashMap<String, String> VERSION_CHECKED = new ConcurrentHashMap<>()
@Field static final int DRAIN_INTERVAL_MS = 1000
@Field static final int DRAIN_BATCH = 200            // frames handed to the parent per drain()
@Field static final long DRAIN_BUDGET_MS = 800L      // a drain() stops starting frames after this
@Field static final int QUEUE_CAP = 2000             // frames beyond this are dropped and counted
@Field static final int MAX_LINE_CHARS = 4096        // a longer message is cut, marked and counted (cut)
@Field static final long BACKLOG_LIMIT_MS = 30000L   // queue at the cap this long: reconnect
@Field static final int CLOSE_CONFIRM_SECS = 5
@Field static final int PEER_DELAY_SECS = 20       // refreshPeers after the socket opens
// Decrypted hub password, kept in memory only (shared/secret-store-driver.groovy)
@Field static final ConcurrentHashMap<String, List<String>> SECRET_CACHE = new ConcurrentHashMap<>()
// The login each purpose ("socket", "peers") waits for, keyed "deviceId|purpose": a token its callback
// must match, so a callback that arrives after disconnect() or a newer login does nothing.
@Field static final ConcurrentHashMap<String, String> LOGIN_PENDING = new ConcurrentHashMap<>()
// The remote hub read refreshPeers() has under way, by device id: [token:, headers:, apps:, notifiers:,
// pending: AtomicInteger, failed:]. All HTTP here is async: a remote hub that does not answer would
// hold a shared worker for minutes whatever the timeout.
@Field static final ConcurrentHashMap<String, Map> PEER_READ = new ConcurrentHashMap<>()
// Whether the socket is open, and since when, by device id. Not state: a driver method that only reads state
// writes the whole store back when it ends, so a drain() could write back a stale "connected" after the
// close callback, and connect() would then skip every reconnect. Empty after a reboot or code save, like
// INTENTIONAL_DISCONNECT; the first frame after a save re-initializes the bridge.
@Field static final ConcurrentHashMap<String, Boolean> CONNECTED = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, Long> CONNECTED_AT = new ConcurrentHashMap<>()
// When connect() last started, by device id. A login answer that arrives after a code save finds no
// LOGIN_PENDING token and opens nothing; checkSilence() reconnects a bridge left down this long with no
// connect started. Longer than the 300 s reconnect backoff, so it never runs ahead of a scheduled connect.
@Field static final ConcurrentHashMap<String, Long> CONNECT_STARTED = new ConcurrentHashMap<>()
@Field static final long CONNECT_STUCK_MS = 600000L

metadata {
    definition(
        name: "Log Monitor Bridge",
        namespace: "iamtrep",
        author: "pj",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/apps/LogMonitor/LogMonitorBridge.groovy"
    ) {
        capability "Actuator"
        capability "Initialize"

        attribute "connectionStatus", "string"

        command "connect"
        command "disconnect"
        command "reconnect"
    }

    preferences {
        input name: "hubAddress", type: "text",
            title: "Hub IP address (leave blank for local hub)",
            required: false, description: "e.g., 192.168.1.100"
        input name: "hubUsername", type: "text",
            title: "Hub username (only for a hub with hub security; clear it to remove the stored password)",
            required: false
        input name: "hubPassword", type: "password",
            title: state.hubPasswordEnc ? "Hub password (stored, enter only to change it)" : "Hub password",
            required: false
        input name: "encryptSecrets", type: "bool", title: "Store the hub password encrypted",
            description: encryptSecretsHelp(), defaultValue: true
        input name: "autoReconnect", type: "bool",
            title: "Auto-reconnect on disconnect", defaultValue: true
        input name: "silenceTimeout", type: "number",
            title: "Reconnect after this many minutes without a log line (0 = never)",
            defaultValue: DEFAULT_SILENCE_MINS, range: "0..1440"
        input name: "pingInterval", type: "number",
            title: "WebSocket ping interval (seconds)",
            defaultValue: 30, range: "10..300"
        input name: "txtEnable", type: "bool",
            title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool",
            title: "Enable debug logging", defaultValue: false, submitOnChange: true
        input name: "traceEnable", type: "bool",
            title: "Enable trace logging (very verbose)", defaultValue: false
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
    storePassword()
    // safety-lint:ok unschedule-kills-timers — the reconnect below re-arms connectionStable
    unschedule()      // before disconnect(), which schedules its own close check
    disconnect()
    initialize()
    if (settings.debugEnable || settings.traceEnable) runIn(1800, "logsOff")
}

void logsOff() {
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

void uninstalled() {
    logDebug "uninstalled()"
    disconnect()
    RECONNECT_ATTEMPTS.remove(device.id as String)
    OWN_CLOSE_AT.remove(device.id as String)
    forgetSecrets()
    LAST_MESSAGE.remove(device.id as String)
    [FRAMES, FRAMES_QUEUED, FRAME_COUNTS, FRAME_COUNTS_SINCE, WANTED, FULL_SINCE, DRAIN_LAST, CLOSING_SEEN, VERSION_CHECKED, PEER_READ,
     CONNECTED, CONNECTED_AT, CONNECT_STARTED].each { it.remove(device.id as String) }
    LOGIN_PENDING.keySet().removeIf { it.startsWith("${device.id}|") }
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
}

void initialize() {
    checkVersion(false)
    // State and settings left by earlier versions. 1.0.9 renamed enableDebug and enableTrace to
    // debugEnable and traceEnable, the names the shared logging helpers read.
    ["intentionalDisconnect", "codeVersion", "reconnectAttempts", "wsConnected", "lastConnectionTime"].each { state.remove(it) }
    [enableDebug: "debugEnable", enableTrace: "traceEnable"].each { String old, String name ->
        if (settings[old] != null) {
            if (settings[old]) device.updateSetting(name, [value: "true", type: "bool"])
            device.removeSetting(old)
        }
    }
    logDebug "initialize()"

    // Close any open socket first: connecting over an open one makes the old socket's close
    // callback schedule a reconnect, which closes the new one, and so on. The flag stays set
    // until connect(), and OWN_CLOSE_AT covers a callback that comes after it.
    INTENTIONAL_DISCONNECT.put(device.id.toString(), true)
    OWN_CLOSE_AT.put(device.id.toString(), now())
    try { interfaces.webSocket.close() } catch (Exception ignored) { }
    setConnected(false)
    reconnectAttempts().set(0)
    clearFrames()
    WANTED.remove(device.id as String)   // fetched again from the parent by the next drain()

    atomicState.remove("logsReceived")
    state.remove("logsReceived")
    state.remove("frameCounts")        // kept by the parent now
    state.remove("frameCountsSince")

    gapDown(gaps(), now())
    sendEvent(name: "connectionStatus", value: "initializing")

    runIn(location.hub.uptime < STARTUP_DELAY_SECS ? STARTUP_DELAY_SECS : 2, "connect", [misfire: "ignore"])
    // Every minute, not every 5: the check also restarts a drain chain that died.
    runEvery1Minute("checkSilence")
    schedule("0 ${new Random().nextInt(60)} 5 * * ?", "refreshPeers")
}

// Tells the parent which Log Monitor instances run on the hub this bridge reads, and which devices they
// notify through, so their lines don't trigger notifications here: two hubs that read each other's logs
// would otherwise answer each other's failed notifications. Read when the socket opens and daily; the
// local hub reports none, its own guards being the parent's.
void refreshPeers() {
    String host = settings.hubAddress as String
    if (isOwnHubAddress(host, location.hub.localIP as String)) {
        parent?.setBridgePeers(device.deviceNetworkId, [apps: [], notifiers: []])
        return
    }
    if (hubUsername) {
        checkSecurity(host, "peers")
        return
    }
    readPeerApps(host, "")
}

// The apps list, then each Log Monitor's settings, all async; the peers are set once every read has
// answered. A read that fails keeps the peers last set. cookie: "" for none, null when the login failed.
private void readPeerApps(String host, String cookie) {
    if (cookie == null) return
    String token = UUID.randomUUID().toString()
    Map headers = cookie ? [Cookie: cookie] : [:]
    PEER_READ.put(device.id as String, [token: token, host: host, headers: headers, apps: [],
                                        notifiers: new ConcurrentHashMap<String, Boolean>(), pending: new AtomicInteger(), failed: false])
    asynchttpGet("peerAppsCallback", [uri: "http://${host}", path: "/hub2/appsList", headers: headers, timeout: 15], [token: token])
}

void peerAppsCallback(resp, data) {
    Map r = peerRead(data)
    if (r == null) return
    List<String> apps
    try {
        if (resp.hasError() || resp.getStatus() != 200) throw new IllegalStateException("HTTP ${resp.getStatus()}")
        apps = peerAppIds(resp.getJson())
    } catch (Exception e) {
        // A hub with hub security and no username set answers with its login page; the guard then has nothing.
        PEER_READ.remove(device.id as String, r)
        logDebug "Could not read the remote hub's Log Monitor instances: ${e.message}"
        return
    }
    r.apps = apps
    if (!apps) {
        finishPeers(r)
        return
    }
    (r.pending as AtomicInteger).set(apps.size())
    apps.each { String id ->
        asynchttpGet("peerStatusCallback", [uri: "http://${r.host}", path: "/installedapp/statusJson/${id}", headers: r.headers, timeout: 15],
                     [token: r.token])
    }
}

void peerStatusCallback(resp, data) {
    Map r = peerRead(data)
    if (r == null) return
    try {
        if (resp.hasError() || resp.getStatus() != 200) throw new IllegalStateException("HTTP ${resp.getStatus()}")
        notifierIds(resp.getJson()).each { String id -> (r.notifiers as Map).put(id, Boolean.TRUE) }
    } catch (Exception e) {
        r.failed = true
        logDebug "Could not read a remote Log Monitor's settings: ${e.message}"
    }
    if ((r.pending as AtomicInteger).decrementAndGet() == 0) finishPeers(r)
}

// The read this callback belongs to, or null when a newer read or a disconnect replaced it.
private Map peerRead(data) {
    Map r = PEER_READ.get(device.id as String)
    return r != null && r.token == data?.token ? r : null
}

private void finishPeers(Map r) {
    if (!PEER_READ.remove(device.id as String, r) || r.failed) return
    List<String> notifiers = ((r.notifiers as Map).keySet() as List<String>).sort()
    parent?.setBridgePeers(device.deviceNetworkId, [apps: r.apps, notifiers: notifiers])
    logNet "Remote hub: ${(r.apps as List).size()} Log Monitor instance(s), ${notifiers.size()} notification device(s)"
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

// ============================================================================
// WebSocket Connection Management
// ============================================================================

void connect() {
    logNet "Connecting to logsocket..."
    unschedule("connect")
    // A connect left over from before the socket opened: connecting again would close it.
    // reconnect() and initialize() clear wsConnected when they want a fresh socket.
    if (wsConnected()) {
        logNet "Already connected; skipping the connect"
        return
    }

    CONNECT_STARTED.put(device.id as String, now())
    try {
        INTENTIONAL_DISCONNECT.put(device.id.toString(), false)
        sendEvent(name: "connectionStatus", value: "connecting")

        String host = hubAddress ? "${hubAddress}" : "127.0.0.1:8080"
        // A hub with hub security may close an unauthenticated logsocket right after the
        // handshake, loopback included. Log in on every connect so an expired session heals on
        // the next reconnect; securityCallback() or loginCallback() opens the socket.
        if (hubUsername) {
            checkSecurity(host, "socket")
            return
        }
        loginAccepted(host)
        openSocket(host, "")
    } catch (Exception e) {
        connectFailed(e)
    }
}

private void openSocket(String host, String cookie) {
    Map opts = [pingInterval: (pingInterval ?: 30).toInteger()]
    if (cookie) opts.headers = [Cookie: cookie]
    interfaces.webSocket.connect(opts, "ws://${host}/logsocket")
    logNet "WebSocket connect initiated"
}

private void connectFailed(Exception e) {
    setConnected(false)
    sendEvent(name: "connectionStatus", value: "error")
    logError "WebSocket connection failed: ${e.message}"
    if (autoReconnect) scheduleReconnect()
}

private void loginFailed() {
    setConnected(false)
    sendEvent(name: "connectionStatus", value: "login failed")
    if (autoReconnect) scheduleReconnect()
}

// The hub turned the login down: retried hourly, reported when it starts and daily (rejectReport).
private void loginRefused(String host, int status) {
    long t = now()
    Long since = state.loginRejectedSince as Long
    String report = rejectReport(since, state.loginRejectReportedAt as Long, t, REJECT_REMIND_MS)
    if (since == null) {
        since = t
        state.loginRejectedSince = t
    }
    if (report != "quiet") {
        state.loginRejectReportedAt = t
        logWarn "Hub login to ${host} was rejected (HTTP ${status})${report == 'first' ? '' : ' since ' + new Date(since).format('yyyy-MM-dd HH:mm', location.timeZone)}; " +
            "check the hub username and password here, or the account on that hub${autoReconnect ? '. Retrying every hour' : ''}"
        loginNotice([kind: report, host: host, since: since])
    }
    setConnected(false)
    sendEvent(name: "connectionStatus", value: "login failed")
    if (autoReconnect) {
        logInfo "Retrying the hub login in ${(REJECT_RETRY_SECS / 60) as int} min"
        runIn(REJECT_RETRY_SECS, "connect", [misfire: "ignore"])
    }
}

// The hub let this bridge in (a session, no hub security, or no login wanted): ends a rejection.
private void loginAccepted(String host) {
    Long since = state.loginRejectedSince as Long
    if (since == null) return
    state.remove("loginRejectedSince")
    state.remove("loginRejectReportedAt")
    logInfo "Hub login to ${host} works again"
    loginNotice([kind: "recovered", host: host, since: since])
}

// An app older than this bridge has no bridgeLoginNotice(); the warning above still stands.
private void loginNotice(Map n) {
    try {
        parent?.bridgeLoginNotice(device.deviceNetworkId, n)
    } catch (Exception e) {
        logDebug "Login notice not passed to the app: ${e.message}"
    }
}

void disconnect() {
    logNet "Disconnecting WebSocket..."
    INTENTIONAL_DISCONNECT.put(device.id.toString(), true)
    OWN_CLOSE_AT.put(device.id.toString(), now())
    LOGIN_PENDING.remove("${device.id}|socket".toString())
    unschedule("connect")

    unschedule("drain")
    clearFrames()
    gapDown(gaps(), now())
    String key = device.id as String
    boolean wasConnected = wsConnected()
    CLOSING_SEEN.remove(key)
    try {
        interfaces.webSocket.close()
        setConnected(false)
        sendEvent(name: "connectionStatus", value: "disconnected")
        logInfo "WebSocket disconnected"
        // A close that never completes keeps the hub's stream held for every client. The
        // platform reports "status: closing" after our own close(); no report is worth a warning.
        if (wasConnected) runIn(CLOSE_CONFIRM_SECS, "closeCheck")
    } catch (Exception e) {
        logError "Error disconnecting WebSocket: ${e.message}"
    }
}

void closeCheck() {
    if (CLOSING_SEEN.get(device.id as String) == null) {
        logWarn "No 'status: closing' ${CLOSE_CONFIRM_SECS} s after close(); the socket may still be open on the hub"
    }
}

void reconnect() {
    logNet "Manual reconnect triggered"
    disconnect()
    runIn(2, "connect", [misfire: "ignore"])
}

private void scheduleReconnect() {
    int attempts = reconnectAttempts().incrementAndGet()

    int delay = Math.min(300, 5 * (2 ** Math.min(attempts - 1, 6)))
    logInfo "Scheduling reconnect in ${delay}s (attempt ${attempts})"
    sendEvent(name: "connectionStatus", value: "reconnecting")
    runIn(delay, "connect", [misfire: "ignore"])
}

// ============================================================================
// WebSocket Event Handlers
// ============================================================================

void webSocketStatus(String message) {
    checkVersion()
    logTrace "WebSocket status: ${message}"
    if (message.contains("status: closing") || message.contains("status: closed")) {
        CLOSING_SEEN.put(device.id as String, now())
    }

    if (message.contains("failure") || message.contains("error")) {
        gapDown(gaps(), now())
        setConnected(false)
        unschedule("connectionStable")
        sendEvent(name: "connectionStatus", value: "error")
        logWarn "WebSocket error: ${message}"

        if (autoReconnect && !INTENTIONAL_DISCONNECT.get(device.id.toString())) {
            scheduleReconnect()
        }
    } else if (message.contains("status: open")) {
        // The old socket's close is reported before the new one opens; a close from here on
        // is this socket's (a secured hub can close right after the handshake).
        OWN_CLOSE_AT.remove(device.id.toString())
        unschedule("connect")
        gapUp(gaps(), now())
        setConnected(true)
        CONNECTED_AT.put(device.id as String, now())
        LAST_MESSAGE.put(device.id as String, now())
        FULL_SINCE.remove(device.id as String)
        runInMillis(DRAIN_INTERVAL_MS, "drain")
        runIn(STABLE_SECS, "connectionStable")
        runIn(PEER_DELAY_SECS, "refreshPeers", [misfire: "ignore"])
        sendEvent(name: "connectionStatus", value: "connected")
        logInfo "WebSocket connected"
    } else if (message.contains("status: closing") || message.contains("status: closed")) {
        Long ownClose = OWN_CLOSE_AT.get(device.id.toString())
        if (ownClose != null && now() - ownClose < OWN_CLOSE_WINDOW_MS) {
            logNet "Ignoring the report of our own close (${message})"
            return
        }
        gapDown(gaps(), now())
        boolean wasOpen = wsConnected()
        Long openedAt = CONNECTED_AT.get(device.id as String)
        setConnected(false)
        unschedule("connectionStable")
        sendEvent(name: "connectionStatus", value: "disconnected")
        // A secured hub closes an unauthenticated logsocket right after the handshake; without
        // this the log shows only "connected" and a reconnect. Warn on the first close and
        // about hourly at the longest backoff.
        if (wasOpen && !hubUsername && openedAt != null && now() - openedAt < QUICK_CLOSE_MS
                && reconnectAttempts().get() % 12 == 0) {
            logWarn "The hub closed the log socket right after connecting; if it has hub security, set Hub username and Hub password"
        }

        if (autoReconnect && !INTENTIONAL_DISCONNECT.get(device.id.toString())) {
            scheduleReconnect()
        }
    }
}

// Minimum work: this runs on the thread that reads the socket, and a slow reader stalls the hub's
// stream for every client. No JSON, no unescaping, no call to the parent.
void parse(String message) {
    String key = device.id as String
    if (VERSION_CHECKED.get(key) != CODE_VERSION) {
        VERSION_CHECKED.put(key, CODE_VERSION)
        checkVersion()
    }
    count("received")
    LAST_MESSAGE.put(key, now())
    // A frame means the socket is open: after a code save the flag is empty until the next open, and
    // checkSilence() restarts the drain only for a bridge it knows is connected. Never overrides a close.
    CONNECTED.putIfAbsent(key, Boolean.TRUE)

    if (!wantedFrame(message, WANTED.get(key))) {
        count("notWatched")
        return
    }
    if (!offerCapped(frames(), framesQueued(), QUEUE_CAP, message)) count("queueDropped")
}

// Called once a second while connected, by a runInMillis chain started when the socket opens.
// Takes a bounded batch off the queue and does what parse() used to do for each frame.
void drain() {
    String key = device.id as String
    try {
        DRAIN_LAST.put(key, now())
        if (WANTED.get(key) == null) fetchWanted()
        checkBacklog(key)
        long start = now()
        List<String> batch = takeBatch(frames(), framesQueued(), DRAIN_BATCH)
        for (int i = 0; i < batch.size(); i++) {
            processFrame(batch[i])
            if (now() - start > DRAIN_BUDGET_MS) {
                // Out of time: the rest goes back on the queue for the next turn.
                requeue(batch.subList(i + 1, batch.size()))
                break
            }
        }
    } catch (Exception e) {
        logDebug "Drain error: ${e.message}"
    } finally {
        // The chain runs while the socket is up; disconnect() and the close callbacks end it.
        if (wsConnected() && !INTENTIONAL_DISCONNECT.get(key)) runInMillis(DRAIN_INTERVAL_MS, "drain")
    }
}

private void requeue(List<String> rest) {
    // Order across a rare overrun is not worth a deque: the rest goes behind what arrived meanwhile.
    rest.each { String f -> if (!offerCapped(frames(), framesQueued(), QUEUE_CAP, f)) count("queueDropped") }
}

private void processFrame(String message) {
    try {
        Map logEntry = new JsonSlurper().parseText(message)

        if (!logEntry?.type) {
            count("noType")
            return
        }

        // Self-monitoring guard: skip own device logs. Ids repeat across hubs, so only a bridge on
        // the local hub (blank, loopback or this hub's own address) can be reading its own device.
        if (logEntry.type == "dev" && logEntry.id?.toString() == device.id.toString() &&
            isOwnHubAddress(settings.hubAddress as String, location.hub.localIP as String)) {
            count("ownDevice")
            return
        }

        // The socket sends the message HTML-escaped (the name comes as it is); undo exactly that, once.
        if (logEntry.msg) {
            String msg = unescapeLogText(logEntry.msg as String)
            // No output needs more, and the app logs each line it sends: the hub's cost of logging a
            // line grows faster than its length.
            String cut = cutLine(msg, MAX_LINE_CHARS)
            if (!cut.is(msg)) count("cut")
            logEntry.msg = cut
        }

        logTrace "Rcv: [${logEntry.type}/${logEntry.level}] ${logEntry.name}"

        parent?.processLogEntry(device.deviceNetworkId, logEntry)
        count("passed")
    } catch (Exception e) {
        count("parseFailed")
        logDebug "Parse error: ${e.message}"
    }
}

// A queue that stays at the cap means the parent can't keep up with what the filters want.
// Reconnecting empties it and starts the stream over.
private void checkBacklog(String key) {
    Long since = FULL_SINCE.get(key)
    boolean full = framesQueued().get() >= QUEUE_CAP
    if (!full) {
        if (since != null) FULL_SINCE.remove(key)
        return
    }
    if (since == null) {
        FULL_SINCE.put(key, now())
    } else if (backlogExceeded(since, now(), BACKLOG_LIMIT_MS)) {
        FULL_SINCE.remove(key)
        logWarn "Backlog at ${QUEUE_CAP} frames for over ${(BACKLOG_LIMIT_MS / 1000) as int} s (${counted('queueDropped')} dropped); reconnecting"
        reconnect()
    }
}

// The parent's wanted set for this bridge, fetched when the cache is empty. The parent also
// pushes a new one through setWanted() whenever its filters change.
private void fetchWanted() {
    try {
        List<String> w = parent?.bridgeWanted(device.deviceNetworkId) as List<String>
        if (w != null) WANTED.put(device.id as String, new HashSet<String>(w))
    } catch (Exception e) {
        logDebug "Could not fetch the wanted set: ${e.message}"
    }
}

// Called by the parent (not a command). null clears the cache; drain() fetches it again.
void setWanted(List<String> pairs) {
    if (pairs == null) WANTED.remove(device.id as String)
    else WANTED.put(device.id as String, new HashSet<String>(pairs))
}

// Polled out rather than cleared, so a frame parse() adds meanwhile is either counted here or stays queued.
private void clearFrames() {
    ConcurrentLinkedQueue<String> q = frames()
    long n = 0L
    while (q.poll() != null) {
        framesQueued().decrementAndGet()
        n++
    }
    if (n) count("queueCleared", n)
    FULL_SINCE.remove(device.id as String)
}

// ============================================================================
// Pure helpers (extracted by tests/test-bridge-queue.groovy: no platform calls, no state)
// ============================================================================

// /logsocket escapes & < > " ' as &amp; &lt; &gt; &quot; &apos; and nothing else. This is the exact
// inverse, in one pass: text that itself holds an entity (a driver logging "&quot;") arrives as
// written. unescapeHtml4 would keep &apos; (not an HTML 4 entity), and a second pass would decode
// entities the source wrote.
// s cut to at most max characters, its end replaced by a note of how many were cut. Never splits a
// surrogate pair. Returns s itself when it fits.
static String cutLine(String s, int max) {
    if (s == null || s.length() <= max) return s
    String note = " [cut: ${s.length() - max} characters]"
    int keep = max - note.length() - 4   // the count in the note grows by at most four digits below
    if (keep > 0 && Character.isHighSurrogate(s.charAt(keep - 1))) keep--
    note = " [cut: ${s.length() - keep} characters]"
    return s.substring(0, Math.max(keep, 0)) + note
}

static String unescapeLogText(String s) {
    if (s == null || s.indexOf('&') < 0) return s
    return s.replaceAll(/&(amp|lt|gt|quot|apos);/) { String all, String n ->
        n == 'amp' ? '&' : n == 'lt' ? '<' : n == 'gt' ? '>' : n == 'quot' ? '"' : "'"
    }
}

// The value of a string field in a logsocket frame, without parsing it. A quote inside a value
// is escaped (\") or HTML-escaped (&quot;), so a '"key":"' in a message can't be mistaken for
// the field.
static String frameField(String frame, String key) {
    String marker = '"' + key + '":"'
    int i = frame.indexOf(marker)
    if (i < 0) return null
    int from = i + marker.length()
    int to = frame.indexOf('"', from)
    return to < 0 ? null : frame.substring(from, to)
}

// Whether a frame can match a filter: its "type/level" pair is in the wanted set. No set yet,
// a frame without both fields, or one of another type, is kept: drain() judges it.
static boolean wantedFrame(String frame, Set<String> wanted) {
    if (wanted == null) return true
    String type = frameField(frame, "type")
    String level = frameField(frame, "level")
    if (type == null || level == null) return true
    // A type the parent's filters have no switch for is judged by drain(), as matchesFilter does.
    if (type != "dev" && type != "app" && type != "sys") return true
    return wanted.contains(type + "/" + level)
}

// Adds a frame unless the queue holds cap of them; false when it was dropped. The counter is
// approximate under concurrent callers (one parse() and one drain() at a time in practice).
static boolean offerCapped(ConcurrentLinkedQueue<String> q, AtomicInteger depth, int cap, String frame) {
    if (depth.get() >= cap) return false
    q.add(frame)
    depth.incrementAndGet()
    return true
}

// Up to n frames from the head of the queue, oldest first.
static List<String> takeBatch(ConcurrentLinkedQueue<String> q, AtomicInteger depth, int n) {
    List<String> out = new ArrayList<String>()
    String f
    while (out.size() < n && (f = q.poll()) != null) {
        out.add(f)
        depth.decrementAndGet()
    }
    return out
}

// True when a bridge address names the hub this code runs on: blank, loopback, localhost or the
// hub's own IP, with any port. Same as LogMonitor.isOwnHubAddress.
static boolean isOwnHubAddress(String address, String hubIp) {
    String a = (address ?: "").trim().toLowerCase().replaceFirst(/^[a-z]+:\/\//, "")
    int slash = a.indexOf('/')
    if (slash >= 0) a = a.substring(0, slash)
    String host = a.replaceFirst(/:\d+$/, "")
    return !host || host == "127.0.0.1" || host == "localhost" || (hubIp && host == hubIp.trim().toLowerCase())
}

// The ids of the Log Monitor instances in a /hub2/appsList answer (the type name is fixed by the
// code; a label can be anything). Anything but that answer gives none.
static List<String> peerAppIds(Object appsList) {
    List<String> ids = []
    if (!(appsList instanceof Map)) return ids
    Closure walk
    walk = { List nodes ->
        nodes.each { node ->
            Map d = (node instanceof Map ? (node as Map).data : null) as Map
            if (d?.type == "Log Monitor" && d.id != null) ids << d.id.toString()
            if (node instanceof Map) walk(((node as Map).children ?: []) as List)
        }
    }
    walk(((appsList as Map).apps ?: []) as List)
    return ids
}

// The devices an app notifies through, from its /installedapp/statusJson answer: the device ids of its
// capability.notification inputs.
static List<String> notifierIds(Object statusJson) {
    if (!(statusJson instanceof Map)) return []
    Set<String> ids = new LinkedHashSet<String>()
    (((statusJson as Map).appSettings ?: []) as List).each { s ->
        if (s instanceof Map && (s as Map).type == "capability.notification") {
            (((s as Map).deviceIdsForDeviceList ?: []) as List).each { ids << it.toString() }
        }
    }
    return ids as List<String>
}

// The values of every header with this name, in any case. An async reply's headers iterate as entries
// with name and value on 2.5.3, and as a Map of Strings on 2.5.0, which keeps one value per name.
static List<String> headerValues(Object headers, String name) {
    List<String> out = []
    if (headers == null) return out
    headers.each { h ->
        Object n, v
        if (h instanceof Map.Entry) {
            n = ((Map.Entry) h).getKey()
            v = ((Map.Entry) h).getValue()
        } else {
            n = h.name
            v = h.value
        }
        if (v != null && !(v instanceof CharSequence)) v = v.value
        if (n != null && v != null && (n as String).equalsIgnoreCase(name)) out << (v as String)
    }
    return out
}

// The login's result: the HUBSESSION cookie, "" when the hub set none, or null when the login failed.
// Success is a redirect away from /login (302 to /). A rejected login answers 200 with the login
// page again, and still sets an unauthenticated session cookie.
static String loginCookie(int status, String location, List<String> setCookies) {
    if (status < 300 || status >= 400 || location?.contains("/login")) return null
    String c = setCookies.find { it.startsWith("HUBSESSION=") }
    return c ? c.tokenize(";")[0] : ""
}

// Whether a hub has hub security, from its answer to GET /logout with no session and no redirect
// followed: "on" for a redirect to /login, "off" for one elsewhere (/), "unknown" for anything else (an
// error, a timeout). Works from another hub; the login answer can't tell: a wrong password on a secured
// hub and any login on a hub without security both answer 200, with no cookie.
static String hubSecurity(int status, String location) {
    if (status < 300 || status >= 400 || !location) return "unknown"
    return location.contains("/login") ? "on" : "off"
}

// A login with no session cookie that the hub did answer (a timeout or a failed call is not an answer):
// the hub turned the username or password down.
static boolean loginRejected(int status, boolean hasError, String cookie) {
    if (cookie != null) return false
    return !(status == 408 || (hasError && status != 200 && (status < 300 || status >= 400)))
}

// What a rejected login reports: "first" when none was rejected before (since null), "remind" once
// remindMs has passed since the last report, else "quiet".
static String rejectReport(Long since, Long reportedAt, long nowMs, long remindMs) {
    if (since == null) return "first"
    if (reportedAt == null || nowMs - reportedAt >= remindMs) return "remind"
    return "quiet"
}

// A form body, URL-encoded.
static String formBody(Map<String, String> fields) {
    return fields.collect { k, v -> URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v ?: "", "UTF-8") }.join("&")
}

// A bridge that should be connected and has started no connect for limitMs: a lost login answer left it down.
static boolean connectOverdue(Long startedAt, long nowMs, long limitMs) {
    return startedAt != null && nowMs - startedAt >= limitMs
}

static boolean backlogExceeded(Long fullSince, long nowMs, long limitMs) {
    return fullSince != null && nowMs - fullSince > limitMs
}

// A gap starts when the socket closes, fails or is not yet open, and ends when it opens.
static void gapDown(Map g, long nowMs) {
    if (g.downSince == null) g.downSince = nowMs
}

static void gapUp(Map g, long nowMs) {
    if (g.downSince == null) return
    g.gaps = ((g.gaps ?: 0) as int) + 1
    g.downMs = ((g.downMs ?: 0L) as long) + (nowMs - (g.downSince as long))
    g.remove("downSince")
}

// End of pure helpers

/**
 * Returns the total count of logs received by this bridge.
 * Can be called by the parent app to display status without attribute overhead.
 */
// Not a command: a parent calling a method that is also declared as a command gets null back.
long getLogsReceivedCount() {
    return counted("received")
}

// Frames dropped because the queue was full; the parent shows it next to the received count.
long getLogsDroppedCount() {
    return counted("queueDropped")
}

// The frame counts, a copy, with the frames still queued, for the parent's accounting.
Map frameCounts() {
    Map m = new HashMap(frameCountMap())
    m.queued = (long) framesQueued().get()
    m.since = FRAME_COUNTS_SINCE.get(device.id as String)
    return m
}

// Called by the parent's Reset counts.
void resetFrameCounts() {
    frameCountMap().clear()
    FRAME_COUNTS_SINCE.put(device.id as String, now())
}

// When the hub last started turning the login down, or null; for the parent's main page.
Long loginRejectedSince() {
    return state.loginRejectedSince as Long
}

// The gaps in the log stream, a copy, for the parent's main page.
Map gapStats() {
    return new HashMap(gaps())
}

private Map gaps() {
    String key = device.id as String
    GAPS.putIfAbsent(key, new ConcurrentHashMap<String, Object>())
    return GAPS.get(key)
}

// ============================================================================
// Hub Login
// ============================================================================

// The password is typed into a preference, then kept encrypted unless encryptSecrets is off.
// Clearing the username removes it.
private void storePassword() {
    if (!hubUsername) {
        writeSecret("hubPassword", null)
        device.removeSetting("hubPassword")
        return
    }
    storeSecrets([hubPassword: "hubPassword"])
}

// With a username set, asks the hub first whether it has hub security, on every connect and peer read:
// one without it is read with no login (a login there is refused, and retrying it never ends), and one
// whose security comes back is logged into again. securityCallback() goes on with purpose.
private void checkSecurity(String host, String purpose) {
    String token = UUID.randomUUID().toString()
    LOGIN_PENDING.put("${device.id}|${purpose}".toString(), token)
    asynchttpGet("securityCallback", [uri: "http://${host}", path: "/logout", followRedirects: false,
                                      textParser: true, timeout: 10], [purpose: purpose, token: token, host: host])
}

void securityCallback(resp, data) {
    String purpose = data?.purpose as String
    if (!LOGIN_PENDING.remove("${device.id}|${purpose}".toString(), data?.token as String)) return
    String host = data.host as String
    int status = resp.getStatus()
    // A redirect not followed comes back as an error with its headers.
    String location = headerValues(resp.getHeaders(), "Location").find()
    String security = hubSecurity(status, location)
    logNet "Hub security check: HTTP ${status}, redirect ${location}: ${security}"
    if (security == "off") {
        if (purpose == "peers") {
            readPeerApps(host, "")
            return
        }
        if (INTENTIONAL_DISCONNECT.get(device.id.toString()) || wsConnected()) return
        logInfo "${host} has no hub security; connecting without the stored hub username"
        loginAccepted(host)
        try {
            openSocket(host, "")
        } catch (Exception e) {
            connectFailed(e)
        }
        return
    }
    // "on", or "unknown" (the check failed): log in as before.
    if (startLogin(host, purpose)) return
    if (purpose == "peers") logDebug "Remote hub's Log Monitor instances not read: no hub password stored"
    else if (!INTENTIONAL_DISCONNECT.get(device.id.toString()) && !wsConnected()) loginFailed()
}

// Starts an async login; loginCallback() goes on with purpose ("socket" or "peers"). False when no
// password is stored. The cookie and the password are never logged.
private boolean startLogin(String host, String purpose) {
    String pw = readSecret("hubPassword", "hubPassword")
    if (!pw) {
        logWarn "A hub username is set but no password is stored; enter the hub password"
        return false
    }
    String token = UUID.randomUUID().toString()
    LOGIN_PENDING.put("${device.id}|${purpose}".toString(), token)
    asynchttpPost("loginCallback", [
        uri: "http://${host}",
        path: "/login",
        requestContentType: "application/x-www-form-urlencoded",
        // asynchttpPost sends a Map body as JSON: a form goes as an encoded String.
        body: formBody([username: hubUsername as String, password: pw]),
        textParser: true,
        timeout: 10
    ], [purpose: purpose, token: token, host: host])
    return true
}

void loginCallback(resp, data) {
    String purpose = data?.purpose as String
    if (!LOGIN_PENDING.remove("${device.id}|${purpose}".toString(), data?.token as String)) return
    String host = data.host as String
    int status = resp.getStatus()
    // A successful login is a 302, which an async POST reports as an error with its headers.
    List<String> cookies = headerValues(resp.getHeaders(), "Set-Cookie")
    String location = headerValues(resp.getHeaders(), "Location").find()
    String cookie = loginCookie(status, location, cookies)
    logNet "Hub login: HTTP ${status}, redirect ${location}, session cookie ${cookie ? 'received' : 'not set'}"
    boolean rejected = loginRejected(status, resp.hasError(), cookie)
    if (cookie == null && !rejected) logWarn "Hub login to ${host} failed: ${resp.hasError() ? resp.getErrorMessage() : 'HTTP ' + status}"
    if (purpose == "peers") {
        if (rejected) logWarn "Hub login to ${host} was rejected (HTTP ${status}); its Log Monitor instances were not read"
        readPeerApps(host, cookie)
        return
    }
    if (INTENTIONAL_DISCONNECT.get(device.id.toString()) || wsConnected()) return
    if (rejected) {
        loginRefused(host, status)
        return
    }
    if (cookie == null) {
        loginFailed()
        return
    }
    loginAccepted(host)
    try {
        openSocket(host, cookie)
    } catch (Exception e) {
        connectFailed(e)
    }
}

void checkSilence() {
    int mins = (silenceTimeout != null ? silenceTimeout : DEFAULT_SILENCE_MINS) as int
    String key = device.id as String
    if (INTENTIONAL_DISCONNECT.get(key)) return
    if (!wsConnected()) {
        // A rejected login has its own hourly retry; without auto-reconnect a closed bridge stays closed,
        // and so does one disconnected by hand (the flag above is lost on a reboot or code save).
        if (!autoReconnect || state.loginRejectedSince != null || device.currentValue("connectionStatus") == "disconnected") return
        Long started = CONNECT_STARTED.get(key)
        if (started == null) {
            // In-memory times are lost on a code push or reboot: start counting now.
            CONNECT_STARTED.put(key, now())
        } else if (connectOverdue(started, now(), CONNECT_STUCK_MS)) {
            logInfo "Not connected, and no connect started for ${CONNECT_STUCK_MS.intdiv(60000L)} min; reconnecting"
            reconnect()
        }
        return
    }
    // The drain chain is a runInMillis chain; if an execution was lost, start it again.
    Long drained = DRAIN_LAST.get(key)
    if (drained == null || now() - drained > 10 * DRAIN_INTERVAL_MS) {
        logInfo "Drain was not running; restarting it"
        runInMillis(DRAIN_INTERVAL_MS, "drain")
    }
    if (mins <= 0) return
    Long last = LAST_MESSAGE.get(key)
    if (last == null) {
        // In-memory times are lost on a code push or reboot: start counting now.
        LAST_MESSAGE.put(key, now())
        return
    }
    long idle = (now() - last) / 60000L
    if (idle >= mins) {
        logInfo "No log line for ${idle} min; reconnecting"
        LAST_MESSAGE.put(key, now())
        reconnect()
    }
}

void connectionStable() {
    reconnectAttempts().set(0)
    logNet "Connection stable for ${STABLE_SECS}s; reconnect backoff reset"
}

private boolean wsConnected() {
    return CONNECTED.get(device.id as String) == Boolean.TRUE
}

private void setConnected(boolean c) {
    CONNECTED.put(device.id as String, c)
}

private AtomicInteger reconnectAttempts() {
    String key = device.id as String
    RECONNECT_ATTEMPTS.putIfAbsent(key, new AtomicInteger())
    return RECONNECT_ATTEMPTS.get(key)
}

private ConcurrentLinkedQueue<String> frames() {
    String key = device.id as String
    FRAMES.putIfAbsent(key, new ConcurrentLinkedQueue<String>())
    return FRAMES.get(key)
}

private AtomicInteger framesQueued() {
    String key = device.id as String
    FRAMES_QUEUED.putIfAbsent(key, new AtomicInteger())
    return FRAMES_QUEUED.get(key)
}

// Loaded from the parent's last save the first time after a restart or code save.
private ConcurrentHashMap<String, Long> frameCountMap() {
    String key = device.id as String
    ConcurrentHashMap<String, Long> c = FRAME_COUNTS.get(key)
    if (c != null) return c
    c = new ConcurrentHashMap<String, Long>()
    Map saved = null
    try {
        saved = parent?.savedFrameCounts(device.deviceNetworkId) as Map
    } catch (Exception e) {
        logDebug "No saved frame counts: ${e.message}"
    }
    ((saved?.counts ?: [:]) as Map).each { n, v -> c.put(n as String, v as Long) }
    ConcurrentHashMap<String, Long> had = FRAME_COUNTS.putIfAbsent(key, c)
    if (had != null) return had
    FRAME_COUNTS_SINCE.putIfAbsent(key, (saved?.since ?: now()) as Long)
    return c
}

private void count(String name, long n = 1L) {
    frameCountMap().merge(name, n, { Long a, Long b -> a + b } as java.util.function.BiFunction)
}

private long counted(String name) {
    return (frameCountMap().get(name) ?: 0L) as long
}


// ── Logging ───────────────────────────────────────────────────────────
//   ⬇️ Rx  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  📦 Ota  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${device.displayName}: " }

void logRx   (String m) { if (debugEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }
void logOta  (String m) { if (txtEnable != false) log.info  logp('📦') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${device.displayName}: ${m}" }
void logDebug(String m) { if (debugEnable) log.debug "${device.displayName}: ${m}" }

// Unset counts as on: an install saved before the setting existed keeps encrypting
boolean secretsEncrypted() {
    return settings?.encryptSecrets != false
}

// The description for the driver's encryptSecrets input
String encryptSecretsHelp() {
    return "Encrypted secrets can be read only on this hub. When moving to another hub, leave this on and enter " +
        "them again there: a backup made with it off holds them in plain text. To carry them over instead, turn " +
        "this off and save, back up, restore the backup on the new hub, then turn it back on. With it off, the " +
        "secrets show in this device's preferences and state and in hub backups. Changing this device to " +
        "another driver erases its encrypted secrets."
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
        String typed = setting ? device?.getSetting(setting)?.toString() : null
        if (encrypting) {
            String plain = typed ?: (setting ? null : state[name] as String)
            if (plain) writeSecret(name, plain)
            if (typed) device.removeSetting(setting)
            return
        }
        if (state[encName] == null) return
        String plain = typed ?: readSecret(name)
        if (!plain) return
        if (setting) {
            if (!typed) device.updateSetting(setting, [value: plain, type: "password"])
        } else {
            state[name] = plain
        }
        state.remove(encName)
        SECRET_CACHE.remove("${device.id}:${name}".toString())
    }
}

// The secret in clear: a value typed in its setting, else the stored one, else null. A ciphertext that
// can't be decrypted (made on another hub, say) is kept, since the failure may be temporary. The cache holds
// it with a null plaintext, so it counts as not stored until a reboot or a code save, which tries it again.
// A decrypt() that throws is not cached: the next read tries again
String readSecret(String name, String setting = null) {
    String typed = setting ? device?.getSetting(setting)?.toString() : null
    if (typed) return typed
    if (!setting && state[name] != null) return state[name] as String
    String encName = "${name}Enc".toString()
    String enc = state[encName] as String
    if (!enc) return null
    String key = "${device.id}:${name}".toString()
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

// Whether a secret is typed or stored, without decrypting it. One that failed to decrypt doesn't count.
// Safe in preferences, which the code save evaluates with no device
boolean hasSecret(String name, String setting = null) {
    if (setting && device?.getSetting(setting)) return true
    if (!setting && state[name] != null) return true
    String enc = state["${name}Enc".toString()] as String
    if (!enc) return false
    List<String> hit = SECRET_CACHE.get("${device?.id}:${name}".toString())
    return hit == null || hit[0] != enc || hit[1] != null
}

// Stores a secret received from a service the way the current mode keeps it; null or empty clears it
void writeSecret(String name, String plain) {
    String key = "${device.id}:${name}".toString()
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

// For uninstalled(): drops every cached plaintext of this device
void forgetSecrets() {
    SECRET_CACHE.keySet().removeIf { String k -> k.startsWith("${device.id}:".toString()) }
}
