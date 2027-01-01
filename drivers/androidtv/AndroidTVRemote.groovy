// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 Hubitat Elevation driver for Google TV / Android TV over the LAN, using the Android TV Remote
 protocol v2 (TLS on 6467 for pairing, 6466 for the remote session). No bridge.

 Pairing: Start Pairing, read the code shown on the TV, enter it with Submit Pairing Code.
 Protocol reference: https://github.com/tronikos/androidtvremote2
 */

metadata {
    definition (
        name: "Android TV Remote",
        namespace: "iamtrep",
        author: "pj",
        description: "Google TV / Android TV remote control over the LAN (Android TV Remote protocol v2)",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/drivers/androidtv/AndroidTVRemote.groovy",
        singleThreaded: true
    )
    {
        capability "Actuator"
        capability "AudioVolume"
        capability "Initialize"
        capability "MediaTransport"
        capability "Switch"

        command "startPairing"
        command "submitPairingCode", [[name: "code", type: "STRING", description: "6 characters shown on the TV"]]
        command "forgetPairing"
        command "findTvs"
        command "connect"
        command "disconnect"
        command "sendKey", [[name: "key", type: "STRING", description: "Android key name (HOME, BACK, DPAD_UP, KEYCODE_5...) or key code number"]]
        command "launchApp", [[name: "appLink", type: "STRING", description: "A link the app handles, such as https://www.youtube.com. Package names no longer launch apps on most TVs"]]
        command "sendText", [[name: "text", type: "STRING", description: "Text for the text field that has focus on the TV, such as a search box"]]

        attribute "networkStatus", "enum", ["online", "offline"]
        attribute "pairing", "enum", ["unpaired", "pairing", "awaiting code", "paired"]
        attribute "currentApp", "string"
    }

    preferences {
        input "tvIP", "string", title: "TV IP address (leave blank to find the TV on the network)", required: false
        if ((state?.foundTvs as Map)?.size() > 1) {
            input name: "tvChoice", type: "enum", title: "TV", options: state.foundTvs
        }
        input name: "imeEnable", type: "bool", title: "Use the TV keyboard link (current app and Send Text)",
            description: "Turn off if the TV shows \"use your mobile device's keyboard\" instead of its on-screen keyboard", defaultValue: true
        input name: "encryptSecrets", type: "bool", title: "Store the pairing key encrypted", description: encryptSecretsHelp(), defaultValue: true
        input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false
        if (debugEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging (decoded protocol messages)", defaultValue: false
        }
    }
}

import groovy.transform.Field
import hubitat.helper.HexUtils
import hubitat.helper.NetworkUtils
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.util.concurrent.ConcurrentHashMap

@Field static final String CODE_VERSION = "0.7.1"
@Field static final int DEBUG_LOG_TIMEOUT = 1800
@Field static final int PAIRING_PORT = 6467
@Field static final String MDNS_SERVICE = "_androidtvremote2._tcp"
@Field static final int SEARCH_TIMEOUT_MS = 5000
@Field static final long REPAIR_SEARCH_MS = 300000L     // at most one search per 5 minutes while the TV is unreachable
@Field static final long ID_SEARCH_MS = 86400000L       // at most one search a day to learn the TV of a typed address
@Field static final int REMOTE_PORT = 6466
@Field static final int WATCHDOG_SECONDS = 30
@Field static final long IDLE_LIMIT_MS = 20000      // the TV pings every 5 s
@Field static final int MAX_BACKOFF_SECONDS = 300
@Field static final int CODE_TIMEOUT_SECONDS = 300
@Field static final long VOLUME_ANSWER_MS = 3000      // a volume message this soon after a volume key answers it
@Field static final int VOLUME_WAIT_MS = 1000        // held volume commands wait this long for the TV's first volume report
@Field static final long POWER_DROP_MS = 10000        // a session lost this soon after turning the TV off means it went to sleep

// Feature bits exchanged in remote_configure / remote_set_active
@Field static final int FEATURE_PING = 1
@Field static final int FEATURE_KEY = 2
@Field static final int FEATURE_IME = 4
@Field static final int FEATURE_POWER = 32
@Field static final int FEATURE_VOLUME = 64
@Field static final int FEATURE_APP_LINK = 512
@Field static final int ACTIVE_FEATURES = 1 | 2 | 4 | 32 | 64 | 512     // PING, KEY, IME, POWER, VOLUME, APP_LINK

@Field static final int DIRECTION_SHORT = 3

// Every KEYCODE_ constant in Android's KeyEvent (AOSP frameworks/base, KEYCODE_UNKNOWN left out), by name
// without the prefix. Digit keys are named "0" to "9"; see keyCode().
@Field static final Map<String, Integer> KEYCODES = [
    SOFT_LEFT: 1, SOFT_RIGHT: 2, HOME: 3, BACK: 4, CALL: 5, ENDCALL: 6, "0": 7, "1": 8, "2": 9, "3": 10,
    "4": 11, "5": 12, "6": 13, "7": 14, "8": 15, "9": 16, STAR: 17, POUND: 18, DPAD_UP: 19, DPAD_DOWN: 20,
    DPAD_LEFT: 21, DPAD_RIGHT: 22, DPAD_CENTER: 23, VOLUME_UP: 24, VOLUME_DOWN: 25, POWER: 26, CAMERA: 27,
    CLEAR: 28, A: 29, B: 30, C: 31, D: 32, E: 33, F: 34, G: 35, H: 36, I: 37, J: 38, K: 39, L: 40, M: 41,
    N: 42, O: 43, P: 44, Q: 45, R: 46, S: 47, T: 48, U: 49, V: 50, W: 51, X: 52, Y: 53, Z: 54, COMMA: 55,
    PERIOD: 56, ALT_LEFT: 57, ALT_RIGHT: 58, SHIFT_LEFT: 59, SHIFT_RIGHT: 60, TAB: 61, SPACE: 62, SYM: 63,
    EXPLORER: 64, ENVELOPE: 65, ENTER: 66, DEL: 67, GRAVE: 68, MINUS: 69, EQUALS: 70, LEFT_BRACKET: 71,
    RIGHT_BRACKET: 72, BACKSLASH: 73, SEMICOLON: 74, APOSTROPHE: 75, SLASH: 76, AT: 77, NUM: 78,
    HEADSETHOOK: 79, FOCUS: 80, PLUS: 81, MENU: 82, NOTIFICATION: 83, SEARCH: 84, MEDIA_PLAY_PAUSE: 85,
    MEDIA_STOP: 86, MEDIA_NEXT: 87, MEDIA_PREVIOUS: 88, MEDIA_REWIND: 89, MEDIA_FAST_FORWARD: 90, MUTE: 91,
    PAGE_UP: 92, PAGE_DOWN: 93, PICTSYMBOLS: 94, SWITCH_CHARSET: 95, BUTTON_A: 96, BUTTON_B: 97, BUTTON_C: 98,
    BUTTON_X: 99, BUTTON_Y: 100, BUTTON_Z: 101, BUTTON_L1: 102, BUTTON_R1: 103, BUTTON_L2: 104,
    BUTTON_R2: 105, BUTTON_THUMBL: 106, BUTTON_THUMBR: 107, BUTTON_START: 108, BUTTON_SELECT: 109,
    BUTTON_MODE: 110, ESCAPE: 111, FORWARD_DEL: 112, CTRL_LEFT: 113, CTRL_RIGHT: 114, CAPS_LOCK: 115,
    SCROLL_LOCK: 116, META_LEFT: 117, META_RIGHT: 118, FUNCTION: 119, SYSRQ: 120, BREAK: 121, MOVE_HOME: 122,
    MOVE_END: 123, INSERT: 124, FORWARD: 125, MEDIA_PLAY: 126, MEDIA_PAUSE: 127, MEDIA_CLOSE: 128,
    MEDIA_EJECT: 129, MEDIA_RECORD: 130, F1: 131, F2: 132, F3: 133, F4: 134, F5: 135, F6: 136, F7: 137,
    F8: 138, F9: 139, F10: 140, F11: 141, F12: 142, NUM_LOCK: 143, NUMPAD_0: 144, NUMPAD_1: 145,
    NUMPAD_2: 146, NUMPAD_3: 147, NUMPAD_4: 148, NUMPAD_5: 149, NUMPAD_6: 150, NUMPAD_7: 151, NUMPAD_8: 152,
    NUMPAD_9: 153, NUMPAD_DIVIDE: 154, NUMPAD_MULTIPLY: 155, NUMPAD_SUBTRACT: 156, NUMPAD_ADD: 157,
    NUMPAD_DOT: 158, NUMPAD_COMMA: 159, NUMPAD_ENTER: 160, NUMPAD_EQUALS: 161, NUMPAD_LEFT_PAREN: 162,
    NUMPAD_RIGHT_PAREN: 163, VOLUME_MUTE: 164, INFO: 165, CHANNEL_UP: 166, CHANNEL_DOWN: 167, ZOOM_IN: 168,
    ZOOM_OUT: 169, TV: 170, WINDOW: 171, GUIDE: 172, DVR: 173, BOOKMARK: 174, CAPTIONS: 175, SETTINGS: 176,
    TV_POWER: 177, TV_INPUT: 178, STB_POWER: 179, STB_INPUT: 180, AVR_POWER: 181, AVR_INPUT: 182,
    PROG_RED: 183, PROG_GREEN: 184, PROG_YELLOW: 185, PROG_BLUE: 186, APP_SWITCH: 187, BUTTON_1: 188,
    BUTTON_2: 189, BUTTON_3: 190, BUTTON_4: 191, BUTTON_5: 192, BUTTON_6: 193, BUTTON_7: 194, BUTTON_8: 195,
    BUTTON_9: 196, BUTTON_10: 197, BUTTON_11: 198, BUTTON_12: 199, BUTTON_13: 200, BUTTON_14: 201,
    BUTTON_15: 202, BUTTON_16: 203, LANGUAGE_SWITCH: 204, MANNER_MODE: 205, "3D_MODE": 206, CONTACTS: 207,
    CALENDAR: 208, MUSIC: 209, CALCULATOR: 210, ZENKAKU_HANKAKU: 211, EISU: 212, MUHENKAN: 213, HENKAN: 214,
    KATAKANA_HIRAGANA: 215, YEN: 216, RO: 217, KANA: 218, ASSIST: 219, BRIGHTNESS_DOWN: 220,
    BRIGHTNESS_UP: 221, MEDIA_AUDIO_TRACK: 222, SLEEP: 223, WAKEUP: 224, PAIRING: 225, MEDIA_TOP_MENU: 226,
    "11": 227, "12": 228, LAST_CHANNEL: 229, TV_DATA_SERVICE: 230, VOICE_ASSIST: 231, TV_RADIO_SERVICE: 232,
    TV_TELETEXT: 233, TV_NUMBER_ENTRY: 234, TV_TERRESTRIAL_ANALOG: 235, TV_TERRESTRIAL_DIGITAL: 236,
    TV_SATELLITE: 237, TV_SATELLITE_BS: 238, TV_SATELLITE_CS: 239, TV_SATELLITE_SERVICE: 240, TV_NETWORK: 241,
    TV_ANTENNA_CABLE: 242, TV_INPUT_HDMI_1: 243, TV_INPUT_HDMI_2: 244, TV_INPUT_HDMI_3: 245,
    TV_INPUT_HDMI_4: 246, TV_INPUT_COMPOSITE_1: 247, TV_INPUT_COMPOSITE_2: 248, TV_INPUT_COMPONENT_1: 249,
    TV_INPUT_COMPONENT_2: 250, TV_INPUT_VGA_1: 251, TV_AUDIO_DESCRIPTION: 252,
    TV_AUDIO_DESCRIPTION_MIX_UP: 253, TV_AUDIO_DESCRIPTION_MIX_DOWN: 254, TV_ZOOM_MODE: 255,
    TV_CONTENTS_MENU: 256, TV_MEDIA_CONTEXT_MENU: 257, TV_TIMER_PROGRAMMING: 258, HELP: 259,
    NAVIGATE_PREVIOUS: 260, NAVIGATE_NEXT: 261, NAVIGATE_IN: 262, NAVIGATE_OUT: 263, STEM_PRIMARY: 264,
    STEM_1: 265, STEM_2: 266, STEM_3: 267, DPAD_UP_LEFT: 268, DPAD_DOWN_LEFT: 269, DPAD_UP_RIGHT: 270,
    DPAD_DOWN_RIGHT: 271, MEDIA_SKIP_FORWARD: 272, MEDIA_SKIP_BACKWARD: 273, MEDIA_STEP_FORWARD: 274,
    MEDIA_STEP_BACKWARD: 275, SOFT_SLEEP: 276, CUT: 277, COPY: 278, PASTE: 279, SYSTEM_NAVIGATION_UP: 280,
    SYSTEM_NAVIGATION_DOWN: 281, SYSTEM_NAVIGATION_LEFT: 282, SYSTEM_NAVIGATION_RIGHT: 283, ALL_APPS: 284,
    REFRESH: 285, THUMBS_UP: 286, THUMBS_DOWN: 287, PROFILE_SWITCH: 288, VIDEO_APP_1: 289, VIDEO_APP_2: 290,
    VIDEO_APP_3: 291, VIDEO_APP_4: 292, VIDEO_APP_5: 293, VIDEO_APP_6: 294, VIDEO_APP_7: 295,
    VIDEO_APP_8: 296, FEATURED_APP_1: 297, FEATURED_APP_2: 298, FEATURED_APP_3: 299, FEATURED_APP_4: 300,
    DEMO_APP_1: 301, DEMO_APP_2: 302, DEMO_APP_3: 303, DEMO_APP_4: 304, KEYBOARD_BACKLIGHT_DOWN: 305,
    KEYBOARD_BACKLIGHT_UP: 306, KEYBOARD_BACKLIGHT_TOGGLE: 307, STYLUS_BUTTON_PRIMARY: 308,
    STYLUS_BUTTON_SECONDARY: 309, STYLUS_BUTTON_TERTIARY: 310, STYLUS_BUTTON_TAIL: 311, RECENT_APPS: 312,
    MACRO_1: 313, MACRO_2: 314, MACRO_3: 315, MACRO_4: 316, EMOJI_PICKER: 317, SCREENSHOT: 318, DICTATE: 319,
    NEW: 320, CLOSE: 321, DO_NOT_DISTURB: 322, PRINT: 323, LOCK: 324, FULLSCREEN: 325, F13: 326, F14: 327,
    F15: 328, F16: 329, F17: 330, F18: 331, F19: 332, F20: 333, F21: 334, F22: 335, F23: 336, F24: 337
]

// Per-device connection state. Kept out of `state`: parse() can run before a command's state
// writes are committed, and the receive buffer changes on every chunk.
@Field static final Map<Long, Map> RUNTIME = new ConcurrentHashMap<Long, Map>()
// supported: false once rawSocket.getPeerCertificate() is found missing (firmware before 2.5.3).
@Field static final Map<String, Boolean> PEER_CERT = new ConcurrentHashMap<String, Boolean>()
// Decrypted client key, kept in memory only (shared/secret-store-driver.groovy): every connect and
// reconnect needs it
@Field static final ConcurrentHashMap<String, List<String>> SECRET_CACHE = new ConcurrentHashMap<>()

Map rt() {
    Map r = RUNTIME.get(device.idAsLong)
    if (r == null) {
        // fresh: no connect or pairing since this entry was made. New driver code empties RUNTIME,
        // so a fresh entry seen by a running watchdog means an update dropped the session.
        r = [mode: null, buf: "", lastRx: 0L, closing: false, gotMessage: false, fresh: true]
        RUNTIME.put(device.idAsLong, r)
    }
    return r
}


// ── Lifecycle ─────────────────────────────────────────────────────────

void uninstalled() {
    forgetSecrets()
}

void installed() {
    logDebug "Installed"
    sendEvent(name: "pairing", value: "unpaired")
    sendEvent(name: "networkStatus", value: "offline")
}

void updated() {
    logCfg "Preferences saved (version ${CODE_VERSION})"
    if (debugEnable || traceEnable) runIn(DEBUG_LOG_TIMEOUT, "logsOff")
    storeSecrets([key: null])
    // Before the TV settings: a pick schedules its own connect, which disconnect() would cancel
    disconnect()
    applyTvSettings()
    initialize()
}

// A TV picked from the list, a typed IP, or a blank IP (search).
private void applyTvSettings() {
    if (tvChoice) {
        Map e = (state.foundTvEntries as List)?.find { it.id == tvChoice }
        device.removeSetting("tvChoice")
        clearFoundTvs()
        if (!e) { logWarn "That TV is no longer in the list; run Find TVs"; return }
        String address = addressFor(e, tvIP as String)
        logInfo "Using the TV at ${address}"
        takeTv(e, address, false)
        return
    }
    if (tvIP) {
        clearFoundTvs()
        // A typed address may be another TV: learn which one again on the next connection
        if (tvIP != state.lastTvIP) {
            state.remove("tvId")
            state.remove("tvName")
            clearVolumeState()
            state.lastTvIP = tvIP
        }
    } else {
        runIn(1, "runSetupSearch", [data: [pair: false]])
    }
}

// Points the device at this TV. A paired device that switches to another TV forgets the pairing.
// connect reads tvIP in its own execution, after the setting written here is saved.
private void takeTv(Map e, String address, boolean pair) {
    boolean other = differentTv(e, state.tvId as String, tvIP as String)
    if (other) clearVolumeState()
    if (state.paired && other) {
        forgetPairing()
        logInfo "This is a different TV; pair it with Start Pairing"
    }
    applyTv(e, address)
    if (state.paired) runIn(2, "connect", [misfire: "ignore"])
    else if (pair) runIn(1, "startPairing")
}

void initialize() {
    device.updateDataValue("driverVersion", CODE_VERSION)
    state.retry = 0
    if (state.paired && tvIP) runIn(2, "connect", [misfire: "ignore"])
}

void logsOff() {
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}


// ── TV discovery ──────────────────────────────────────────────────────

// One TV from an mDNS result: its id is the `bt` TXT record, which stays the same when the IP changes.
// Addresses come as a List (getMDNSServiceResults) or a comma-separated String (getMDNSEntries).
Map tvEntry(Map r) {
    String id = (r?.textRecords instanceof Map ? r.textRecords.bt : null)?.toString()?.trim()?.toUpperCase()
    def v4 = r?.ip4Addresses
    List<String> ips = (v4 instanceof Collection ? v4 : v4?.toString()?.split(",") as List)
        ?.collect { it?.toString()?.trim() }?.findAll { it } ?: []
    if (!id || !ips) return null
    String name = r.name?.toString() ?: id
    return [id: id, name: name, ips: ips, label: "${name} (${ips[0]})".toString()]
}

List<Map> tvEntries(List results) {
    Map<String, Map> byId = [:]
    (results ?: []).each { r ->
        Map e = tvEntry(r as Map)
        if (!e) return
        Map seen = byId[e.id]
        if (seen) seen.ips = (seen.ips + e.ips).unique()
        else byId[e.id] = e
    }
    return byId.values() as List
}

Map entryWithId(List<Map> entries, String id) {
    entries?.find { it.id == id?.toUpperCase() }
}

// The one TV advertising this address; null when none does, or several do (some TVs advertise others' addresses).
Map entryWithAddress(List<Map> entries, String ip) {
    List<Map> m = entries?.findAll { ip in it.ips } ?: []
    m.size() == 1 ? m[0] : null
}

String addressFor(Map entry, String current) {
    current in entry.ips ? current : entry.ips[0]
}

// The TV's new address, or null when it isn't found or still advertises the current one.
String repairAddress(List<Map> entries, String id, String current) {
    Map e = entryWithId(entries, id)
    if (!e || current in e.ips) return null
    return addressFor(e, current)
}

// A session is up, or starting, while the remote socket is open and the TV spoke within the idle limit.
boolean sessionUp(String mode, long lastRx, long nowMs, long limitMs) {
    return mode == "remote" && nowMs - lastRx <= limitMs
}

// send: the session is ready. hold: it is starting. full: it is starting and 20 commands already wait.
String commandRoute(String mode, boolean ready, int held) {
    if (mode != "remote") return "drop"
    if (ready) return "send"
    return held < 20 ? "hold" : "full"
}

boolean searchDue(Long last, long nowMs, long minMs) {
    last == null || nowMs - last >= minMs
}

// Whether a lost session follows a POWER key sent while the TV was on: some TVs (TCL) close it and
// stop answering instead of reporting off.
boolean offByDrop(Long powerOffAt, long nowMs, long windowMs) {
    powerOffAt != null && nowMs - powerOffAt <= windowMs
}

// Whether this entry is another TV than the device's: by id when known, else by the current address.
boolean differentTv(Map entry, String tvId, String current) {
    if (tvId) return entry.id != tvId.toUpperCase()
    return current ? !(current in entry.ips) : false
}

// Blocks for SEARCH_TIMEOUT_MS: call it from a scheduled method, never from a command or updated().
List<Map> searchTvs() {
    state.lastSearch = now()
    long t0 = now()
    List results
    try {
        results = NetworkUtils.getMDNSServiceResults(MDNS_SERVICE, SEARCH_TIMEOUT_MS)
    } catch (e) {
        logDebug "mDNS search failed: ${e.class.simpleName}: ${e.message}"
        return []
    }
    List<Map> found = tvEntries(results)
    logDebug "mDNS search took ${now() - t0} ms: ${found.size()} TVs"
    return found
}

private void applyTv(Map e, String address) {
    device.updateSetting("tvIP", [type: "string", value: address])
    state.lastTvIP = address
    state.tvId = e.id
    state.tvName = e.name
}

// Volume trust and level belong to one TV: a box that passes volume over HDMI-CEC must not inherit them.
private void clearVolumeState() {
    state.remove("volumeTrusted")
    state.remove("volumeMax")
    state.remove("volumeLevel")
}

private void clearFoundTvs() {
    state.remove("foundTvs")
    state.remove("foundTvEntries")
}

void findTvs() {
    runIn(1, "runSetupSearch", [data: [pair: false]])
}

// Takes the only TV found when no address is set, or lists several under TV.
void runSetupSearch(Map data) {
    boolean pair = data?.pair as boolean
    List<Map> found = searchTvs()
    if (!found) {
        logWarn "No Android TV or Google TV found. Check that the TV is on and on the hub's network " +
                "(mDNS doesn't cross VLANs or subnets), or enter its IP address"
        return
    }
    if (found.size() == 1) {
        Map e = found[0]
        clearFoundTvs()
        logInfo "Found a TV at ${e.ips[0]}" +
                (tvIP && differentTv(e, state.tvId as String, tvIP as String) ? "; to use it, clear the IP address and save" : "")
        if (!tvIP) takeTv(e, e.ips[0], pair)
        return
    }
    state.foundTvs = found.collectEntries { [(it.id): it.label] }
    state.foundTvEntries = found
    logInfo "Found ${found.size()} TVs: choose one under TV and save" + (pair ? ", then Start Pairing" : "")
}


// ── Pairing ───────────────────────────────────────────────────────────

void startPairing() {
    if (!tvIP) { runIn(1, "runSetupSearch", [data: [pair: true]]); return }
    disconnect()
    if (!state.cert || !hasSecret("key")) generateIdentity()
    sendEvent(name: "pairing", value: "pairing")
    rt().fresh = false
    rt().certRead = false
    // The pairing hash needs the TV's public key: the pairing socket gives the TV's certificate on
    // firmware with getPeerCertificate(), otherwise readTvCertificate() reads it first.
    if (PEER_CERT.supported == false) readTvCertificate()
    else openPairingSession()
}

void readTvCertificateNow() { readTvCertificate() }

// Firmware without getPeerCertificate() (before 2.5.3): the certificate comes from a TLS 1.2 handshake
// on a plain socket, where it is sent in the clear. A TV that only allows TLS 1.3 can't pair this way.
private void readTvCertificate() {
    Map r = rt()
    r.mode = "hello"
    r.buf = ""
    r.closing = false
    logNet "Reading the TV certificate from ${tvIP}:${PAIRING_PORT}"
    if (!pairingConnect([byteInterface: true])) return
    interfaces.rawSocket.sendMessage(clientHelloHex())
    runIn(10, "pairingTimeout")
}

// Opens the pairing port. A TV that doesn't answer makes connect throw (after about 30 s when
// nothing answers); end the attempt then, or `pairing` would stay at "pairing".
private boolean pairingConnect(Map opts) {
    long t0 = now()
    try {
        interfaces.rawSocket.connect(opts, tvIP, PAIRING_PORT)
        return true
    } catch (e) {
        logError "Pairing failed: no connection to the TV on port ${PAIRING_PORT} after ${now() - t0} ms (${e.class.simpleName}: ${e.message})"
        endPairing()
        return false
    }
}

void pairingTimeout() {
    if (rt().mode in ["hello", "pair"] && device.currentValue("pairing") == "pairing") {
        logError "No pairing response from the TV"
        endPairing()
    }
}

void codeTimeout() {
    if (rt().mode == "pair" && device.currentValue("pairing") == "awaiting code") {
        logWarn "No pairing code entered in ${CODE_TIMEOUT_SECONDS.intdiv(60)} minutes; pairing cancelled"
        endPairing()
    }
}

// A pairing attempt that ends without success: back to the earlier pairing's session, if there is one.
private void endPairing() {
    unschedule("pairingTimeout")
    unschedule("codeTimeout")
    closeSocketLater()
    rt().mode = null
    sendEvent(name: "pairing", value: state.paired ? "paired" : "unpaired")
    if (state.paired) runIn(2, "connect", [misfire: "ignore"])
}

void openPairingSession() {
    Map r = rt()
    r.mode = "pair"
    r.buf = ""
    r.closing = false
    logNet "Opening the pairing session"
    Map opts = tlsOptions()
    if (opts == null) { endPairing(); return }
    if (!pairingConnect(opts)) return
    if (!r.certRead) {
        String cert = peerCertificate()
        if (cert == null) {
            closeSocketLater()
            runInMillis(500, "readTvCertificateNow")
            return
        }
        state.tvCert = cert
        logNet "Got the TV certificate from the pairing socket"
        logTrace "TV certificate: ${cert.replace('\n', '|')}"
    }
    r.certRead = false
    sendFrame(outer(pMsg(10, pStr(1, "atvremote") + pStr(2, "Hubitat"))))
    runIn(10, "pairingTimeout")
}

// The TV's certificate as PEM, or null when the firmware can't give it.
private String peerCertificate() {
    try {
        String cert = interfaces.rawSocket.getPeerCertificate()
        if (cert) return cert
        logDebug "The pairing socket gave no TV certificate; reading it from a TLS 1.2 handshake"
    } catch (MissingMethodException ignored) {
        PEER_CERT.supported = false
        logDebug "This firmware can't read the TV certificate from the pairing socket; reading it from a TLS 1.2 handshake"
    } catch (e) {
        logWarn "Reading the TV certificate from the pairing socket failed (${e.class.simpleName}: ${e.message}); reading it from a TLS 1.2 handshake"
    }
    return null
}

void submitPairingCode(String code) {
    code = code?.trim()?.toUpperCase()
    if (!(code ==~ /[0-9A-F]{6}/)) { logWarn "The code must be 6 hex characters"; return }
    if (rt().mode != "pair" || device.currentValue("pairing") != "awaiting code") {
        logWarn "No pairing in progress; run Start Pairing first"
        return
    }
    def cf = CertificateFactory.getInstance("X.509")
    def client = cf.generateCertificate(new ByteArrayInputStream(state.cert.getBytes("US-ASCII"))).publicKey
    def server = cf.generateCertificate(new ByteArrayInputStream(state.tvCert.getBytes("US-ASCII"))).publicKey
    byte[] secret = pairingSecret([client.modulus, client.publicExponent, server.modulus, server.publicExponent], code)
    logTrace "pairing hash: client modulus ${client.modulus.bitLength()} bits ${client.modulus.toString(16).take(16)}…, exponent ${client.publicExponent}; " +
             "TV modulus ${server.modulus.bitLength()} bits ${server.modulus.toString(16).take(16)}…, exponent ${server.publicExponent}; " +
             "digest[0] ${(secret[0] & 0xFF) == Integer.parseInt(code.substring(0, 2), 16) ? 'matches' : 'does not match'} the code"
    if ((secret[0] & 0xFF) != Integer.parseInt(code.substring(0, 2), 16)) {
        logWarn "The code doesn't match; check it and try again"
        return
    }
    logCmd "Sending pairing secret"
    // Not traced: this frame is the pairing secret.
    sendFrame(outer(pMsg(40, pBytes(1, hexOf(secret)))), false)
}

// SHA-256 over the client modulus and exponent, the TV modulus and exponent (each as even-length hex), then the
// last four characters of the code. Pure so a test can run it.
private byte[] pairingSecret(List<BigInteger> numbers, String code) {
    MessageDigest md = MessageDigest.getInstance("SHA-256")
    numbers.each { BigInteger v ->
        md.update(HexUtils.hexStringToByteArray(evenHex(v.toString(16))))
    }
    md.update(HexUtils.hexStringToByteArray(code.substring(2)))
    return md.digest()
}

void forgetPairing() {
    disconnect()
    state.remove("paired")
    state.remove("tvCert")
    clearVolumeState()
    sendEvent(name: "pairing", value: "unpaired")
    logCfg "Pairing forgotten; the client certificate is kept"
}

private void handlePairingMessage(String hex) {
    Map<Integer, List> m = pDecode(hex)
    // Message 41 echoes the pairing secret.
    logTrace "pair rx ${m.containsKey(41) ? '41 (pairing secret, not shown)' : pDump(hex)}"
    Long status = pFirst(m, 2) as Long
    if (status != 200L) {
        logError "Pairing failed with status ${status}"
        endPairing()
        return
    }
    if (m.containsKey(11)) {
        logRx "pairing_request_ack"
        String encoding = pMsg(1, pInt(1, 3) + pInt(2, 6))     // hexadecimal, 6 symbols
        sendFrame(outer(pMsg(20, encoding + pInt(3, 1))))        // preferred role: input
    } else if (m.containsKey(20)) {
        logRx "options"
        sendFrame(outer(pMsg(30, pMsg(1, pInt(1, 3) + pInt(2, 6)) + pInt(2, 1))))
    } else if (m.containsKey(31)) {
        logRx "configuration_ack"
        unschedule("pairingTimeout")
        sendEvent(name: "pairing", value: "awaiting code")
        runIn(CODE_TIMEOUT_SECONDS, "codeTimeout")
        logInfo "Enter the code shown on the TV with Submit Pairing Code"
    } else if (m.containsKey(41)) {
        logInfo "Paired"
        unschedule("codeTimeout")
        state.paired = true
        sendEvent(name: "pairing", value: "paired")
        closeSocketLater()
        runIn(2, "connect", [misfire: "ignore"])
    } else {
        logDebug "Unhandled pairing message ${hex}"
    }
}

private String outer(String body) { pInt(1, 2) + pInt(2, 200) + body }


// ── Remote session ────────────────────────────────────────────────────

void connect() {
    if (!state.paired || !tvIP) { logWarn "Not paired"; return }
    Map r = rt()
    // A second session replaces the first, and the box closes it during setup.
    if (sessionUp(r.mode as String, (r.lastRx ?: 0L) as long, now(), IDLE_LIMIT_MS)) { logInfo "Already connected"; return }
    if (r.pending) logWarn "Dropped ${(r.pending as List).size()} command(s) sent before the last session was ready"
    r.fresh = false
    r.mode = "remote"
    r.ready = false
    r.textField = null
    r.pending = []
    r.buf = ""
    r.closing = false
    r.gotMessage = false
    r.lastRx = now()
    r.lastPingAt = 0L
    r.pingCount = 0
    r.power = null
    r.muted = null
    r.volumeAim = null
    r.volumeSeen = false
    logNet "Connecting to ${tvIP}:${REMOTE_PORT}"
    long t0 = now()
    try {
        Map opts = tlsOptions()
        if (opts == null) { r.mode = null; return }
        interfaces.rawSocket.connect(opts, tvIP, REMOTE_PORT)
        logTrace "remote connect returned after ${now() - t0} ms"
    } catch (java.net.SocketException e) {
        logWarn "The TV refused the connection after ${now() - t0} ms (${e.message}); it may need pairing again"
        r.mode = null   // else the retry sees a live session and gives up
        scheduleReconnect()
        return
    } catch (e) {
        logWarn "Connect failed after ${now() - t0} ms: ${e.class.simpleName}: ${e.message}"
        r.mode = null
        scheduleReconnect()
        return
    }
    runIn(WATCHDOG_SECONDS, "watchdog", [misfire: "ignore"])
}

// What `pairing` becomes when a pairing is cut short, or null when none is open.
String pairingAfterCut(String pairing, boolean paired) {
    return pairing in ["pairing", "awaiting code"] ? (paired ? "paired" : "unpaired") : null
}

void disconnect() {
    unschedule("watchdog")
    unschedule("connect")
    unschedule("repairSearch")
    // Both pairing timers need mode "pair" or "hello", which is cleared below: without this the attribute stays at
    // "awaiting code". Not endPairing(): it schedules a connect, and callers decide what comes next.
    unschedule("pairingTimeout")
    unschedule("codeTimeout")
    String cut = pairingAfterCut(device.currentValue("pairing") as String, state.paired as boolean)
    if (cut) sendEvent(name: "pairing", value: cut)
    closeSocket()
    rt().mode = null
    if (device.currentValue("networkStatus") != "offline") sendEvent(name: "networkStatus", value: "offline")
}

void watchdog() {
    Map r = rt()
    if (r.mode == null && r.fresh && state.paired && tvIP) {
        // Only connect() schedules the watchdog and disconnect() cancels it, so the session was meant to be open.
        // runIn replaces a connect already scheduled, such as initialize()'s after a reboot.
        logNet "The driver code changed; reconnecting"
        sendEvent(name: "networkStatus", value: "offline")
        runIn(1, "connect", [misfire: "ignore"])
        return
    }
    if (r.mode != "remote") return
    if (now() - (r.lastRx as long) > IDLE_LIMIT_MS) {
        logWarn "No message from the TV in ${IDLE_LIMIT_MS / 1000 as int} s; reconnecting"
        closeSocket()
        r.mode = null
        scheduleReconnect()
        return
    }
    runIn(WATCHDOG_SECONDS, "watchdog", [misfire: "ignore"])
}

private void scheduleReconnect() {
    sendEvent(name: "networkStatus", value: "offline")
    int n = (state.retry ?: 0) as int
    int delay = Math.min(MAX_BACKOFF_SECONDS, 5 * (1 << Math.min(n, 6)))
    state.retry = n + 1
    logSched "Reconnecting in ${delay} s"
    if (state.paired && state.tvId && searchDue(state.lastSearch as Long, now(), REPAIR_SEARCH_MS)) {
        // The search schedules the connect: a connect queued behind a running search would run twice
        runIn(1, "repairSearch", [data: [delay: delay], misfire: "ignore"])
    } else {
        runIn(delay, "connect", [misfire: "ignore"])
    }
}

// The TV may have a new address: find it by its id and connect there, else retry after the backoff.
void repairSearch(Map data) {
    List<Map> found = searchTvs()
    String ip = repairAddress(found, state.tvId as String, tvIP as String)
    if (!ip) {
        runIn((data?.delay ?: 5) as int, "connect", [misfire: "ignore"])
        return
    }
    logInfo "${state.tvName ?: 'The TV'} moved from ${tvIP} to ${ip}"
    applyTv(entryWithId(found, state.tvId as String), ip)
    state.retry = 0
    runIn(1, "connect", [misfire: "ignore"])
}

// A device set up with a typed address: find which TV answers there.
void learnTvId() {
    state.lastIdSearch = now()
    Map e = entryWithAddress(searchTvs(), tvIP as String)
    if (!e) return
    state.tvId = e.id
    state.tvName = e.name
    state.lastTvIP = tvIP
    logDebug "Identified the TV at ${tvIP}"
}

private void handleRemoteMessage(String hex) {
    Map<Integer, List> m = pDecode(hex)
    Map r = rt()
    if (!r.gotMessage) {
        r.gotMessage = true
        state.retry = 0
        sendEvent(name: "networkStatus", value: "online")
        if (!state.tvId && searchDue(state.lastIdSearch as Long, now(), ID_SEARCH_MS)) runIn(5, "learnTvId")
    }
    if (m.containsKey(8)) {                                     // remote_ping_request
        Long val1 = pFirst(pDecode(pFirst(m, 8) as String), 1) as Long
        long t = now()
        long gap = r.lastPingAt ? t - (r.lastPingAt as long) : 0L
        r.lastPingAt = t
        r.pingCount = ((r.pingCount ?: 0) as int) + 1
        // The first ping and any unusual gap only: a steady once-a-minute line would fill the log while nothing happens.
        if (r.pingCount == 1 || gap > 7000 || (gap > 0 && gap < 3000)) {
            logTrace "ping #${r.pingCount} val1=${val1} gap=${gap} ms ${pDump(hex)}"
        }
        sendFrame(pMsg(9, pInt(1, val1 ?: 0L)), false)
        return
    }
    logTrace "rx ${pDump(hex)}"
    logRx "message fields ${m.keySet()}"
    if (m.containsKey(1)) {                                     // remote_configure
        Map<Integer, List> cfg = pDecode(pFirst(m, 1) as String)
        int supported = ((pFirst(cfg, 1) ?: 0L) as Long).intValue()
        Map<Integer, List> info = cfg.containsKey(2) ? pDecode(pFirst(cfg, 2) as String) : [:]
        String vendor = utf8(pFirst(info, 2) as String)
        String model = utf8(pFirst(info, 1) as String)
        if (vendor) device.updateDataValue("manufacturer", vendor)
        if (model) device.updateDataValue("model", model)
        device.updateDataValue("driverVersion", CODE_VERSION)
        // Some TVs hide their on-screen keyboard while a remote with IME is connected
        r.features = (imeEnable == false ? ACTIVE_FEATURES & ~FEATURE_IME : ACTIVE_FEATURES) & supported
        logCfg "TV ${vendor} ${model} supports features ${supported}; using ${r.features}"
        String devInfo = pInt(3, 1) + pStr(4, "1") + pStr(5, "atvremote") + pStr(6, "1.0.0")
        sendFrame(pMsg(1, pInt(1, r.features as long) + pMsg(2, devInfo)))
    } else if (m.containsKey(2)) {                              // remote_set_active
        sendFrame(pMsg(2, pInt(1, (r.features ?: ACTIVE_FEATURES) as long)))
    } else if (m.containsKey(3)) {                              // remote_error: code, then the rejected message
        Map<Integer, List> err = pDecode(pFirst(m, 3) as String)
        String rejected = err.containsKey(2) ? pDump(pFirst(err, 2) as String) : ""
        logWarn "TV rejected ${rejected} (error ${pFirst(err, 1)}); reconnecting"
        if (rejected.startsWith("90:")) {
            logWarn "No app on the TV opens this link. Package names stopped launching apps after a Google Play update " +
                    "in August 2026; use a link the app handles, such as https://www.youtube.com"
        }
        // The session went quiet or closed within 45 s of every error seen, so start a fresh one now.
        closeSocketLater()
        r.mode = null
        runIn(1, "connect", [misfire: "ignore"])
    } else if (m.containsKey(20)) {                             // remote_ime_key_inject: app, and the text field with focus
        Map<Integer, List> ime = pDecode(pFirst(m, 20) as String)
        if (ime.containsKey(1)) {
            String app = utf8(pFirst(pDecode(pFirst(ime, 1) as String), 12) as String)
            if (app) sendEvent(name: "currentApp", value: app)
        }
        noteTextField(r, ime.containsKey(2) ? pDecode(pFirst(ime, 2) as String) : null)
    } else if (m.containsKey(21)) {                             // remote_ime_batch_edit: the keyboard opened (1) or closed (0)
        Map<Integer, List> edit = pDecode(pFirst(m, 21) as String)
        r.imeCounter = (pFirst(edit, 1) ?: 0L) as Long
    } else if (m.containsKey(22)) {                             // remote_ime_show_request: the text field after an edit
        Map<Integer, List> show = pDecode(pFirst(m, 22) as String)
        if (show.containsKey(2)) noteTextField(r, pDecode(pFirst(show, 2) as String))
    } else if (m.containsKey(23)) {                             // cursor moved; carries no field counter
    } else if (m.containsKey(40)) {                             // remote_start
        boolean on = ((pFirst(pDecode(pFirst(m, 40) as String), 1) ?: 0L) as Long) != 0L
        r.power = on ? "on" : "off"
        sendEvent(name: "switch", value: r.power)
        // The session is ready at the first remote_start, as androidtvremote2 has it. Some TVs report their volume
        // just after it, so a held volume command waits for that report.
        if (!r.ready) {
            if (awaitsVolume(r.pending as List, r.volumeSeen == true)) runInMillis(VOLUME_WAIT_MS, "sessionReady", [misfire: "ignore"])
            else sessionReady()
        }
    } else if (m.containsKey(50)) {                             // remote_set_volume_level
        noteVolume(r, pDecode(pFirst(m, 50) as String))
        r.volumeSeen = true
        if (r.power != null && !r.ready) sessionReady()
    } else {
        logDebug "Unhandled message ${hex}"
    }
}

private void noteVolume(Map r, Map<Integer, List> v) {
    long max = (pFirst(v, 6) ?: 0L) as Long
    if (max <= 0) return                                    // no level: a box that sends volume to the TV over CEC
    long level = (pFirst(v, 7) ?: 0L) as Long
    boolean muted = ((pFirst(v, 8) ?: 0L) as Long) != 0L
    // Trust volume only from a TV that answers volume keys. A box that passes volume to the TV
    // over HDMI-CEC reports its own volume around power changes, which says nothing about the TV's.
    if (!state.volumeTrusted) {
        if (now() - ((r.lastVolumeKeyAt ?: 0L) as long) > VOLUME_ANSWER_MS) {
            logTrace "volume ${level}/${max} not in answer to a volume key; ignored"
            return
        }
        state.volumeTrusted = true
        logCfg "The TV reports its volume; setVolume enabled"
    }
    state.volumeMax = max
    state.volumeLevel = level
    if ((r.volumeAim as Map)?.level == level) r.volumeAim = null
    sendEvent(name: "volume", value: Math.round(level * 100.0 / max) as int, unit: "%")
    r.muted = muted ? "muted" : "unmuted"
    sendEvent(name: "mute", value: r.muted)
}

// Sends what was held while the session started.
void sessionReady() {
    Map r = rt()
    if (r.mode != "remote" || r.ready || r.power == null) return     // a timer left from an earlier session
    r.ready = true
    List held = (r.pending ?: []) as List
    r.pending = []
    held.each { Map c ->
        if (c.command) "${c.command}"(*(c.args as List))
        else sendRemote(c.hex as String, c.key as Integer)
    }
}

boolean awaitsVolume(List held, boolean volumeSeen) {
    return !volumeSeen && held?.any { Map c -> c.command in ["setVolume", "mute", "unmute"] }
}


// ── Commands ──────────────────────────────────────────────────────────

void on() {
    if (holdCommand("on")) return
    if (powerState() != "on") sendKeyCode(KEYCODES.POWER)
}

void off() {
    if (holdCommand("off")) return
    if (powerState() != "off") sendKeyCode(KEYCODES.POWER)
}

// What the TV last said in this session: a command held until the session is ready may run in the same execution
// as the switch or mute event, before currentValue returns the new value.
private String powerState() {
    Map r = rt()
    return r.mode == "remote" && r.ready ? r.power : device.currentValue("switch")
}

private String muteState() {
    return rt().muted ?: device.currentValue("mute")
}

void volumeUp() { sendKeyCode(KEYCODES.VOLUME_UP) }

void volumeDown() { sendKeyCode(KEYCODES.VOLUME_DOWN) }

void mute() {
    if (holdCommand("mute")) return
    if (muteState() != "muted") sendKeyCode(KEYCODES.VOLUME_MUTE)
}

void unmute() {
    if (holdCommand("unmute")) return
    if (muteState() != "unmuted") sendKeyCode(KEYCODES.VOLUME_MUTE)
}

// The TV doesn't report playback state, so transportStatus is never set.
void play() { sendKeyCode(KEYCODES.MEDIA_PLAY) }

void pause() { sendKeyCode(KEYCODES.MEDIA_PAUSE) }

void stop() { sendKeyCode(KEYCODES.MEDIA_STOP) }

// The protocol has no absolute volume command: step with volume keys from the last reported level.
void setVolume(volumelevel) {
    if (!state.volumeTrusted) {
        logWarn "This TV doesn't report its volume, so setVolume can't set it; use volume up or down"
        return
    }
    if (holdCommand("setVolume", [volumelevel])) return
    long max = (state.volumeMax ?: 0L) as long
    if (max <= 0) { logWarn "Volume range not known yet"; return }
    long target = Math.round((volumelevel as BigDecimal) * max / 100.0)
    long steps = target - volumeBase((state.volumeLevel ?: 0L) as long, rt().volumeAim as Map, now(), VOLUME_ANSWER_MS)
    int key = steps > 0 ? KEYCODES.VOLUME_UP : KEYCODES.VOLUME_DOWN
    Math.min(Math.abs(steps), 50L).times { sendKeyCode(key) }
}

// The level to step from: the reported one, or where the volume keys just sent lead while the TV's answers
// to them are still due.
long volumeBase(long reported, Map aim, long nowMs, long windowMs) {
    return aim && nowMs - (aim.at as long) <= windowMs ? aim.level as long : reported
}

// Untyped: a rule or a script may pass the key code as a number.
void sendKey(keyArg) {
    Integer code = keyCode(keyArg?.toString(), KEYCODES)
    if (code == null) { logWarn "Unknown key ${keyArg}"; return }
    sendKeyCode(code)
}

// A bare number is a key code (7 is code 7, the digit 0). KEYCODE_7 is the key named 7 (code 14); a
// KEYCODE_ number that names no key is a key code, as before the digit names existed.
Integer keyCode(String keyArg, Map<String, Integer> codes) {
    String key = keyArg?.trim()?.toUpperCase()
    if (!key) return null
    String name = key.replaceFirst(/^KEYCODE_/, "")
    Integer code = (name != key || !(key ==~ /\d+/)) ? codes[name] : null
    return code ?: (name ==~ /\d+/ ? name as Integer : null)
}

void launchApp(String appLink) {
    appLink = appLink?.trim()
    if (!appLink) return
    // The TV opens a link only when an installed app handles it. A bare package name is sent as a
    // market:// launch link, the form that worked before a Google Play update in August 2026.
    if (!(appLink ==~ /^[A-Za-z][A-Za-z0-9+.-]*:.*/)) appLink = "market://launch?id=${appLink}"
    logCmd "Launch ${appLink}"
    sendRemote(pMsg(90, pStr(1, appLink)))
}

// The edit carries the counters of the TV's last text-field message, or 0 before any, as androidtvremote2 does.
// The box drops an edit whose field counter is ahead of its own or far behind it, without an error. It
// takes the counter it last reported (a cursor move or two behind is fine), and it takes 0/0 at any time.
// The counters in the box's message 21 (1/1 while the keyboard is up) are not the field's and get dropped.
void sendText(textArg) {
    String text = textArg?.toString()
    if (!text) return
    if (imeEnable == false) { logWarn "Send Text needs the TV keyboard link; turn it on in Preferences"; return }
    Map r = rt()
    logCmd "Text (${text.length()} characters)"     // the text may be a password: only trace shows it
    long end = text.length() - 1
    String field = pInt(1, end) + pInt(2, end) + pStr(3, text)
    Map tf = r.textField as Map
    long ime = tf ? (r.imeCounter ?: 0L) as long : 0L
    long counter = tf ? tf.counter as long : 0L
    sendRemote(pMsg(21, pInt(1, ime) + pInt(2, counter) + pMsg(3, pInt(1, 1) + pMsg(2, field))))
}

// Field 2 of messages 20 and 22: counter, value, cursor start and end. Null when no text field has focus.
private void noteTextField(Map r, Map<Integer, List> status) {
    if (status == null) {
        r.textField = null
        return
    }
    String value = utf8(pFirst(status, 2) as String) ?: ""
    r.textField = [counter: (pFirst(status, 1) ?: 0L) as Long, value: value]
    logTrace "Text field: \"${value}\""
}

private void sendKeyCode(int code) {
    logCmd "Key ${code}"
    sendRemote(pMsg(10, pInt(1, code) + pInt(2, DIRECTION_SHORT)), code)
}

// What the driver must remember about a key at the moment it goes out.
private void noteKeySent(Map r, Integer code) {
    if (code == KEYCODES.POWER && powerState() == "on") r.powerOffAt = now()
    if (code in [KEYCODES.VOLUME_UP, KEYCODES.VOLUME_DOWN, KEYCODES.VOLUME_MUTE]) r.lastVolumeKeyAt = now()
    if (code in [KEYCODES.VOLUME_UP, KEYCODES.VOLUME_DOWN] && state.volumeTrusted) {
        long base = volumeBase((state.volumeLevel ?: 0L) as long, r.volumeAim as Map, now(), VOLUME_ANSWER_MS)
        long level = base + (code == KEYCODES.VOLUME_UP ? 1L : -1L)
        r.volumeAim = [level: Math.max(0L, Math.min((state.volumeMax ?: 0L) as long, level)), at: now()]
    }
}

// A command sent before the session is ready waits for it: the box closes the session, or refuses the
// command with remote_error 2, when one arrives before its setup messages are answered.
private void sendRemote(String msgHex, Integer key = null) {
    Map r = rt()
    if (holdUntilReady(r, [hex: msgHex, key: key])) return
    if (r.mode != "remote") { logWarn "Not connected"; return }
    if (key != null) noteKeySent(r, key)
    sendFrame(msgHex)
}

// Holds a command whose keys depend on the TV's state: it runs again when the session is ready and the TV
// has reported its power.
private boolean holdCommand(String command, List args = []) {
    return holdUntilReady(rt(), [command: command, args: args])
}

// True when the session is still starting: the item is held, or dropped when too many already wait.
private boolean holdUntilReady(Map r, Map item) {
    List held = (r.pending ?: []) as List
    switch (commandRoute(r.mode as String, r.ready == true, held.size())) {
        case "hold":
            r.pending = held + [item]
            logDebug "The session isn't ready yet; the command waits for it"
            return true
        case "full":
            logWarn "Too many commands while the session starts; dropped one"
            return true
        default:
            return false
    }
}


// ── Socket ────────────────────────────────────────────────────────────

void parse(String hex) {
    Map r = rt()
    r.lastRx = now()
    if (traceEnable && r.mode != "remote") logTrace "chunk ${hex.length() / 2 as int} bytes, mode ${r.mode}, buffered ${((r.buf ?: '') as String).length() / 2 as int} bytes"
    if (r.mode == "hello") {
        r.buf = (r.buf as String) + hex
        String certHex = certificateFromHandshake(r.buf as String)
        if (certHex) {
            r.mode = null
            unschedule("pairingTimeout")
            state.tvCert = pem("CERTIFICATE", HexUtils.hexStringToByteArray(certHex))
            logNet "Got the TV certificate (${certHex.length() / 2 as int} bytes DER)"
            logTrace "TV certificate: ${state.tvCert.replace('\n', '|')}"
            r.certRead = true
            closeSocketLater()
            runInMillis(500, "openPairingSession")
        }
        return
    }
    r.buf = (r.buf as String) + hex
    while (true) {
        List lenPos = readVarint(r.buf as String, 0)
        if (lenPos == null) break
        int len = (lenPos[0] as Long).intValue()
        int start = lenPos[1] as int
        if ((r.buf as String).length() < start + len * 2) break
        String msg = (r.buf as String).substring(start, start + len * 2)
        r.buf = (r.buf as String).substring(start + len * 2)
        if (r.mode == "pair") handlePairingMessage(msg)
        else if (r.mode == "remote") handleRemoteMessage(msg)
    }
}

void socketStatus(String message) {
    Map r = rt()
    if (r.closing) return
    r.closing = true                       // the platform repeats this call until close()
    logWarn "Socket (${r.mode}): ${message}"
    // Work after close() here threw InterruptedException, so close and recover on another thread.
    r.droppedMode = r.mode
    r.mode = null
    runInMillis(100, "socketDropped", [misfire: "ignore"])
}

void socketDropped() {
    Map r = rt()
    try { interfaces.rawSocket.close() } catch (ignored) { }
    if (r.droppedMode == "remote") {
        if (offByDrop(r.powerOffAt as Long, now(), POWER_DROP_MS)) {
            logInfo "The TV closed the connection after turning off; it may not answer until turned on by hand"
            sendEvent(name: "switch", value: "off")
        }
        r.powerOffAt = null
        scheduleReconnect()
    }
    else if (r.droppedMode in ["hello", "pair"]) endPairing()   // "hello": a TV that closes the plain socket before sending its certificate
    r.droppedMode = null
}

private void closeSocket() {
    rt().closing = true
    try { interfaces.rawSocket.close() } catch (ignored) { }
}

// For closes decided inside parse() (or code it calls): closing the remote socket from there makes the
// platform throw InterruptedException around socketStatus, outside the driver's code; a scheduled close
// doesn't. Closing the pairing socket after a rejected code still logs it, whatever the delay.
private void closeSocketLater() {
    rt().closing = true
    runInMillis(20, "closeSocketNow")
}

void closeSocketNow() {
    try { interfaces.rawSocket.close() } catch (ignored) { }
}

private void sendFrame(String msgHex, boolean trace = true) {
    if (trace) logTrace "tx ${rt().mode == 'pair' ? 'pair ' : ''}${pDump(msgHex)}"
    interfaces.rawSocket.sendMessage(pvarint(msgHex.length() / 2 as long) + msgHex)
}

// Null when the client key can't be read; the caller stops.
private Map tlsOptions() {
    String key = clientKey()
    if (key == null) return null
    // Before 2.5.3, caCertificate is required alongside certificate/privateKey; any certificate works with ignoreSSLIssues.
    return [secureSocket: true, ignoreSSLIssues: true, byteInterface: true,
            certificate: state.cert, privateKey: key, caCertificate: state.cert]
}

// The private key is kept encrypted with the hub's key unless encryptSecrets is off, so the device
// page's state doesn't show it. A plain key from an earlier version is encrypted on first use.
private String clientKey() {
    if (state.key && secretsEncrypted()) storeSecrets([key: null])
    boolean stored = hasSecret("key")
    String plain = readSecret("key")
    if (plain == null && stored) {
        // The certificates and state.paired stay, so the pairing works again if the key becomes readable
        logError "The client key can't be read, as after a hub restore or migration; pair again with Start Pairing"
        sendEvent(name: "pairing", value: "unpaired")
    } else if (plain != null && state.paired && device.currentValue("pairing") == "unpaired") {
        sendEvent(name: "pairing", value: "paired")
    }
    return plain
}


// ── TLS 1.2 handshake (certificate only) ──────────────────────────────

private String clientHelloHex() {
    String exts = "000A00060004001D0017" +              // supported_groups: x25519, secp256r1
                  "000B00020100" +                      // ec_point_formats: uncompressed
                  "000D000A00080401080404010201" +      // signature_algorithms
                  "FF01000100"                          // renegotiation_info
    String suites = "C02FC030009C009D002F0035"
    String body = "0303" + randomHex(32) + "00" + hex16(suites.length() / 2 as int) + suites + "0100" +
                  hex16(exts.length() / 2 as int) + exts
    String hs = "01" + String.format("%06X", body.length() / 2 as int) + body
    return "160301" + hex16(hs.length() / 2 as int) + hs
}

// Returns the first certificate (DER hex) of the Certificate handshake message, or null if incomplete.
private String certificateFromHandshake(String hex) {
    StringBuilder hs = new StringBuilder()
    int i = 0
    while (i + 10 <= hex.length()) {
        int type = Integer.parseInt(hex.substring(i, i + 2), 16)
        int len = Integer.parseInt(hex.substring(i + 6, i + 10), 16)
        if (i + 10 + len * 2 > hex.length()) break
        if (type == 0x16) hs.append(hex.substring(i + 10, i + 10 + len * 2))
        i += 10 + len * 2
    }
    String h = hs.toString()
    int j = 0
    while (j + 8 <= h.length()) {
        int type = Integer.parseInt(h.substring(j, j + 2), 16)
        int len = Integer.parseInt(h.substring(j + 2, j + 8), 16)
        if (j + 8 + len * 2 > h.length()) return null
        if (type == 0x0B) {
            int certLen = Integer.parseInt(h.substring(j + 14, j + 20), 16)
            return h.substring(j + 20, j + 20 + certLen * 2)
        }
        j += 8 + len * 2
    }
    return null
}


// ── Client identity (self-signed RSA certificate) ─────────────────────

private void generateIdentity() {
    long t0 = now()
    def kpg = KeyPairGenerator.getInstance("RSA")
    kpg.initialize(2048)
    def kp = kpg.generateKeyPair()
    List sigAlg = derSeq(derOid("1.2.840.113549.1.1.11"), [0x05, 0x00])
    List name = derSeq(derTlv(0x31, derSeq(derOid("2.5.4.3"), derUtf8("atvremote-hubitat"))))
    List tbs = derSeq(derTlv(0xA0, derInt(2G)), derInt(new BigInteger(64, new Random())), sigAlg, name,
                      derSeq(derGenTime("20260101000000Z"), derGenTime("20501231235959Z")), name, bytesOf(kp.public.encoded))
    def signer = Signature.getInstance("SHA256withRSA")
    signer.initSign(kp.private)
    signer.update(toBytes(tbs))
    byte[] certDer = toBytes(derSeq(tbs, sigAlg, derTlv(0x03, [0] + bytesOf(signer.sign()))))
    state.cert = pem("CERTIFICATE", certDer)
    writeSecret("key", pem("PRIVATE KEY", kp.private.encoded))
    logCfg "Generated the client certificate in ${now() - t0} ms"
}

private List derLen(int n) {
    if (n < 0x80) return [n]
    List b = []
    while (n > 0) { b.add(0, n & 0xFF); n = n >> 8 }
    return [0x80 | b.size()] + b
}
private List derTlv(int tag, List body) { [tag] + derLen(body.size()) + body }
private List derSeq(List... parts) { derTlv(0x30, parts.flatten()) }
private List derInt(BigInteger v) { derTlv(0x02, bytesOf(v.toByteArray())) }
private List derUtf8(String s) { derTlv(0x0C, bytesOf(s.getBytes("UTF-8"))) }
private List derGenTime(String s) { derTlv(0x18, bytesOf(s.getBytes("US-ASCII"))) }
private List derOid(String dotted) {
    List p = dotted.tokenize('.').collect { it as long }
    List out = [(int) (p[0] * 40 + p[1])]
    p.drop(2).each { long v ->
        List enc = [(int) (v & 0x7F)]
        v = v >> 7
        while (v > 0) { enc.add(0, (int) ((v & 0x7F) | 0x80)); v = v >> 7 }
        out.addAll(enc)
    }
    return derTlv(0x06, out)
}
private List bytesOf(byte[] a) { a.collect { it & 0xFF } }
private byte[] toBytes(List l) { l.collect { (byte) it } as byte[] }
private String pem(String label, byte[] der) {
    String b64 = der.encodeBase64().toString()
    return "-----BEGIN ${label}-----\n" + b64.toList().collate(64)*.join().join("\n") + "\n-----END ${label}-----"
}


// ── Protobuf (hex strings) ────────────────────────────────────────────

private String pvarint(long v) {
    StringBuilder s = new StringBuilder()
    while (v >= 0x80 || v < 0) {
        s.append(String.format("%02X", (int) ((v & 0x7F) | 0x80)))
        v = v >>> 7
    }
    s.append(String.format("%02X", (int) v))
    return s.toString()
}
private String pKey(int field, int wireType) { pvarint(((long) field << 3) | wireType) }
private String pInt(int field, long v) { pKey(field, 0) + pvarint(v) }
private String pBytes(int field, String hex) { pKey(field, 2) + pvarint(hex.length() / 2 as long) + hex }
private String pStr(int field, String s) { pBytes(field, hexOf(s.getBytes("UTF-8"))) }
private String pMsg(int field, String bodyHex) { pBytes(field, bodyHex) }

// [value, nextIndex] or null when the varint is incomplete
private List readVarint(String hex, int i) {
    long v = 0L
    int shift = 0
    while (i + 2 <= hex.length()) {
        int b = Integer.parseInt(hex.substring(i, i + 2), 16)
        i += 2
        v |= ((long) (b & 0x7F)) << shift
        if ((b & 0x80) == 0) return [v, i]
        shift += 7
    }
    return null
}

// field number -> values: Long for varints, hex String for length-delimited fields
private Map<Integer, List> pDecode(String hex) {
    Map<Integer, List> out = [:]
    if (!hex) return out
    int i = 0
    while (i < hex.length()) {
        List kp = readVarint(hex, i)
        if (kp == null) break
        long key = kp[0] as Long
        i = kp[1] as int
        int field = (int) (key >>> 3)
        int wt = (int) (key & 7)
        def value
        if (wt == 0) {
            List vp = readVarint(hex, i)
            if (vp == null) break
            value = vp[0]
            i = vp[1] as int
        } else if (wt == 2) {
            List lp = readVarint(hex, i)
            if (lp == null) break
            int len = (lp[0] as Long).intValue()
            i = lp[1] as int
            value = hex.substring(i, Math.min(hex.length(), i + len * 2))
            i += len * 2
        } else if (wt == 5) {
            value = hex.substring(i, Math.min(hex.length(), i + 8)); i += 8
        } else if (wt == 1) {
            value = hex.substring(i, Math.min(hex.length(), i + 16)); i += 16
        } else {
            break
        }
        if (!out.containsKey(field)) out[field] = []
        out[field] << value
    }
    return out
}
private def pFirst(Map<Integer, List> m, int field) { m[field] ? m[field][0] : null }

// Readable protobuf dump for trace logs: nested messages in {}, printable strings quoted, other bytes as hex.
private String pDump(String hex, int depth = 0) {
    Map<Integer, List> m = pDecodeStrict(hex)
    if (m == null) return "0x${hex}"
    List parts = []
    m.each { Integer f, List vals ->
        vals.each { v ->
            if (v instanceof String) {
                String s = (v as String)
                // A nested message's tag and length bytes can both be printable, such as "b$" before a
                // 36-character package name, so a message made only of text and messages wins over text.
                boolean nested = depth < 6 && looksNested(s, depth)
                String text = nested ? null : printable(s)
                Map<Integer, List> inner = (text == null && !nested && depth < 6) ? pDecodeStrict(s) : null
                if (nested || inner != null) parts << "${f}:{${pDump(s, depth + 1)}}"
                else if (text != null) parts << "${f}:\"${text}\""
                else parts << "${f}:0x${s.length() > 64 ? s.take(64) + '…(' + (s.length() / 2 as int) + ' bytes)' : s}"
            } else {
                parts << "${f}:${v}"
            }
        }
    }
    return parts.join(" ")
}

// True when the bytes parse whole as length-delimited fields only, each non-empty printable text or itself nested
private boolean looksNested(String hex, int depth) {
    if (!hex || hex.length() % 2) return false
    int i = 0
    while (i < hex.length()) {
        List kp = readVarint(hex, i)
        if (kp == null) return false
        long key = kp[0] as Long
        if ((key & 7) != 2 || (key >>> 3) == 0) return false
        List lp = readVarint(hex, kp[1] as int)
        if (lp == null) return false
        int start = lp[1] as int
        int end = start + (lp[0] as Long).intValue() * 2
        if (end > hex.length() || end <= start) return false
        String s = hex.substring(start, end)
        if (printable(s) == null && !(depth < 5 && looksNested(s, depth + 1))) return false
        i = end
    }
    return true
}

// pDecode that returns null unless the whole buffer parses as well-formed fields
private Map<Integer, List> pDecodeStrict(String hex) {
    if (!hex || hex.length() % 2) return null
    int i = 0
    while (i < hex.length()) {
        List kp = readVarint(hex, i)
        if (kp == null) return null
        long key = kp[0] as Long
        int field = (int) (key >>> 3)
        int wt = (int) (key & 7)
        if (field == 0) return null
        i = kp[1] as int
        if (wt == 0) {
            List vp = readVarint(hex, i); if (vp == null) return null; i = vp[1] as int
        } else if (wt == 2) {
            List lp = readVarint(hex, i); if (lp == null) return null
            i = (lp[1] as int) + ((lp[0] as Long).intValue() * 2)
        } else if (wt == 5) { i += 8 } else if (wt == 1) { i += 16 } else return null
        if (i > hex.length()) return null
    }
    return pDecode(hex)
}

private String printable(String hex) {
    if (!hex) return ""
    byte[] b = HexUtils.hexStringToByteArray(hex)
    for (byte x : b) { int c = x & 0xFF; if (c < 0x20 || c > 0x7E) return null }
    return new String(b, "US-ASCII")
}

private String hexOf(byte[] b) { b.encodeHex().toString().toUpperCase() }
private String utf8(String hex) { hex ? new String(HexUtils.hexStringToByteArray(hex), "UTF-8") : null }
private String evenHex(String h) { h.length() % 2 ? "0" + h : h }
private String hex16(int n) { String.format("%04X", n) }
private String randomHex(int n) { Random r = new Random(); (1..n).collect { String.format("%02X", r.nextInt(256)) }.join() }


// ── Logging ───────────────────────────────────────────────────────────
//   ⬇️ Rx  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  📦 Ota  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${device.displayName}: " }

void logRx   (String m) { if (debugEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${device.displayName}: ${m}" }
void logDebug(String m) { if (debugEnable) log.debug "${device.displayName}: ${m}" }
void logOta  (String m) { if (txtEnable != false) log.info  logp('📦') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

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
