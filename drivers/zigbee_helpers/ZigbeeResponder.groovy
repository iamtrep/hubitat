// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 *  Zigbee Responder — hub-wide responder for Zigbee cluster reads Hubitat does not
 *  forward to driver parse() (currently Time cluster 0x000A; OTA 0x0019 stub).
 *  The hub answers Time cluster reads itself since firmware 2.5.0.157, so the 0x000A
 *  path is historical; the driver stays as a template for other frames.
 *
 *  One virtual-device instance opens a single WebSocket to the hub's /zigbeeLogsocket,
 *  filters inbound frames by cluster + opt-in deviceId, and emits a ZCL response on
 *  behalf of the originating device using `he raw 0x${srcDni}`. Replaces the
 *  per-driver WebSocket pattern, which doesn't scale to many devices.
 *
 */

import groovy.transform.CompileStatic
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

@Field static final String CODE_VERSION = '0.3.9'

// Sub-second WS re-delivery dedup, keyed by hub device id, value = [sig, ts].
// In-JVM only — lost on hub reboot, which is fine for sub-second dedup. Bounded
// by the operator-configured allowlist size, so unbounded growth isn't a risk.
// Shared by every responder device, which run in parallel, so a frame two responders
// both hear is answered once; put() records and returns the prior entry atomically.
@Field static final ConcurrentHashMap<String, Map> timeRequestDedup = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, Map> otaRequestDedup  = new ConcurrentHashMap<>()

// Per device, in memory: the allowed-id lists parse() reads (CFG) and the WebSocket flags (WS). parse() runs for every
// Zigbee frame on the hub and never touches state: in a driver, a method that touches state writes the whole store back
// when it ends, so concurrent frames would race on it, and singleThreaded would queue every frame behind the last.
// Lost on a push or reboot; cfg() rebuilds the lists from settings.
@Field static final ConcurrentHashMap<String, Map> CFG = new ConcurrentHashMap<>()
@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, Boolean>> WS = new ConcurrentHashMap<>()

metadata {
    definition(name: 'Zigbee Responder', namespace: 'iamtrep', author: 'pj',
               importUrl: 'https://raw.githubusercontent.com/iamtrep/hubitat/main/drivers/zigbee_helpers/ZigbeeResponder.groovy') {
        capability 'Initialize'
        capability 'Configuration'
        capability 'Refresh'

        attribute 'wsStatus', 'enum', ['disconnected', 'connecting', 'connected', 'failed', 'idle']

        command 'reconnect', [[name: 'Force a WebSocket reconnect']]
    }

    preferences {
        input name: 'txtEnable',   type: 'bool', title: '<b>Enable info logging</b>',
              defaultValue: true
        input name: 'debugEnable', type: 'bool', title: '<b>Enable debug logging</b>',
              description: 'Auto-disables after 30 minutes.', defaultValue: false, submitOnChange: true
        if (debugEnable) {
            input name: 'traceEnable', type: 'bool', title: '<b>Enable trace logging</b>',
                  defaultValue: false
        }

        input name: 'enableTimeResponder', type: 'bool',
              title: '<b>Enable Time cluster (0x000A) responder</b>',
              description: 'When on, responds to Read Attributes on the Time cluster from devices listed below.',
              defaultValue: true

        input name: 'timeResponderDeviceIds', type: 'string',
              title: '<b>Allowed device IDs (Time)</b>',
              description: 'Comma-separated hub device IDs to respond on behalf of. Empty = respond to no one (safe default). Use the integer id from the device page URL.',
              defaultValue: ''

        input name: 'timeResponderUnixEpochDeviceIds', type: 'string',
              title: '<b>Unix-epoch device IDs (Time)</b>',
              description: 'Comma-separated device IDs that should receive Unix-epoch (1970) seconds instead of ZigBee-epoch (2000). Used for firmware that misinterprets the ZCL Time spec — equivalent to Z2M\'s customTimeResponse("1970_UTC") mode. WRONG for spec-compliant devices: they will see a clock ~30 years in the future. Subset of the Allowed Device IDs list.',
              defaultValue: ''

        input name: 'enableOtaResponder', type: 'bool',
              title: '<b>Enable OTA (0x0019) Query-Next-Image responder</b>',
              description: 'When on, replies NO_IMAGE_AVAILABLE (status 0x98) to OTA Query Next Image requests from devices listed below. Quiets the per-second retry chatter from devices that have no Hubitat-side OTA image.',
              defaultValue: false

        input name: 'otaResponderDeviceIds', type: 'string',
              title: '<b>Allowed device IDs (OTA)</b>',
              description: 'Comma-separated hub device IDs. Empty = respond to no one.',
              defaultValue: ''
    }
}

// ══════════════════════════════════════════════════════════════════════════
// LIFECYCLE
// ══════════════════════════════════════════════════════════════════════════

void installed() {
    logCfg "installed v${CODE_VERSION}"
    state.clear()
    initialize()
}

void updated() {
    logCfg "updated"
    // safety-lint:ok unschedule-kills-timers — checkCodeVersion only calls updated(), which this run is
    unschedule()
    disconnectZigbeeLogSocket()
    initialize()
}

void initialize() {
    logCfg "initialize v${CODE_VERSION}"

    if (state.version != CODE_VERSION) {
        logVer "New version: ${CODE_VERSION} (was: ${state.version})"
        state.version = CODE_VERSION
    }

    if (settings?.debugEnable || settings?.traceEnable) runIn(1800, 'logsOff', [overwrite: true])

    // 0.3.7 and earlier kept these in state.
    ['timeAllowedIds', 'timeUnixEpochIds', 'otaAllowedIds', 'wsConnected', 'wsReconnectPending', 'wsIntentionalClose'].each { state.remove(it) }
    Map c = buildCfg()
    CFG.put(device.id.toString(), c)
    logCfg "Time responder: ${settings?.enableTimeResponder ? 'ENABLED' : 'disabled'}, " +
            "allowedIds=${c.time}, unixEpochIds=${c.unix}"
    logCfg "OTA responder:  ${settings?.enableOtaResponder ? 'ENABLED' : 'disabled'}, " +
            "allowedIds=${c.ota}"

    if (responderActive(settings?.enableTimeResponder != false, (List) c.time, settings?.enableOtaResponder != false, (List) c.ota)) {
        runIn(2, 'connectZigbeeLogSocket', [overwrite: true, misfire: 'ignore'])
    } else {
        // Nothing to answer: keep off the hub's Zigbee message stream.
        logCfg "no responder has devices listed; not connecting"
        sendEvent(name: 'wsStatus', value: 'idle')
    }
}

void uninstalled() {
    logCfg "uninstalled"
    disconnectZigbeeLogSocket()
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    initialize()
}

void configure() {
    logCfg "configure"
    initialize()
}

void refresh() {
    Map c = cfg()
    if (txtEnable) logInfo "ws=${ws().connected}, " +
            "time=${settings?.enableTimeResponder ? 'on' : 'off'} allowed=${c.time} unixEpoch=${c.unix}, " +
            "ota=${settings?.enableOtaResponder ? 'on' : 'off'} allowed=${c.ota}"
}

private Map buildCfg() {
    return [time: parseAllowedIds(settings?.timeResponderDeviceIds as String),
            unix: parseAllowedIds(settings?.timeResponderUnixEpochDeviceIds as String),
            ota : parseAllowedIds(settings?.otaResponderDeviceIds as String)]
}

// The allowed-id lists, from memory. Empty memory means a push or reboot: rebuild from settings, and once, from a job
// that may touch state, re-initialize if the code version changed.
private Map cfg() {
    String k = device.id.toString()
    Map c = CFG.get(k)
    if (c != null) return c
    if (CFG.putIfAbsent(k, buildCfg()) == null) runInMillis(100, 'checkCodeVersion')
    return CFG.get(k)
}

void checkCodeVersion() {
    if (state.version != CODE_VERSION) updated()  // updated() closes the open socket before reconnecting
}

private ConcurrentHashMap<String, Boolean> ws() {
    return WS.computeIfAbsent(device.id.toString(), { String k -> new ConcurrentHashMap<String, Boolean>() } as java.util.function.Function)
}

void reconnect() {
    logCmd 'reconnect requested'
    disconnectZigbeeLogSocket()
    runIn(2, 'connectZigbeeLogSocket', [overwrite: true, misfire: 'ignore'])
}

// ══════════════════════════════════════════════════════════════════════════
// WEBSOCKET LIFECYCLE
// ══════════════════════════════════════════════════════════════════════════

void connectZigbeeLogSocket() {
    ws().putAll([reconnectPending: false, intentionalClose: false, connected: false])
    sendEvent(name: 'wsStatus', value: 'connecting')
    logNet 'connecting to ws://127.0.0.1:8080/zigbeeLogsocket'
    try {
        interfaces.webSocket.connect('ws://127.0.0.1:8080/zigbeeLogsocket')
        logInfo 'zigbeeLogsocket connect initiated'
    } catch (Exception e) {
        ws().connected = false
        sendEvent(name: 'wsStatus', value: 'failed')
        logWarn "connect failed: ${e.message}"
        scheduleZigbeeLogSocketReconnect()
    }
}

void disconnectZigbeeLogSocket() {
    unschedule('connectZigbeeLogSocket')
    ws().putAll([reconnectPending: false, intentionalClose: true, connected: false])
    sendEvent(name: 'wsStatus', value: 'disconnected')
    try {
        interfaces.webSocket.close()
        logNet 'close requested'
    } catch (Exception e) {
        logNet "close exception: ${e.message}"
    }
}

private void scheduleZigbeeLogSocketReconnect() {
    if (ws().intentionalClose == true) return
    // put() returns the previous value, so only one caller schedules the reconnect.
    if (ws().put('reconnectPending', true) == true) return
    logWarn 'reconnect in 10s'
    // must run: a lost reconnect leaves the socket closed, and reconnectPending blocks every later one
    runIn(10, 'connectZigbeeLogSocket', [overwrite: true, misfire: 'ignore'])
}

void webSocketStatus(String status) {
    String normalized = status?.trim()?.toLowerCase()
    logNet "webSocketStatus: ${status}"
    if (normalized in ['open', 'status: open']) {
        ws().putAll([connected: true, reconnectPending: false, intentionalClose: false])
        sendEvent(name: 'wsStatus', value: 'connected')
        logInfo 'zigbeeLogsocket connected'
        unschedule('connectZigbeeLogSocket')
        return
    }
    if (normalized in ['closing', 'status: closing']) return

    boolean isClosed  = normalized in ['closed', 'status: closed']
    boolean isFailure = normalized?.startsWith('failure')
    if (isClosed || isFailure) {
        ws().connected = false
        sendEvent(name: 'wsStatus', value: 'disconnected')
        if (ws().intentionalClose == true) {
            logNet 'closed intentionally'
            return
        }
        if (isFailure) logWarn "ws failure: ${status}"
        else           logWarn 'ws closed unexpectedly'
        scheduleZigbeeLogSocketReconnect()
    } else {
        logDebug "webSocketStatus: unhandled '${status}'"
    }
}

// ══════════════════════════════════════════════════════════════════════════
// FRAME INGEST & ROUTING
// ══════════════════════════════════════════════════════════════════════════

// ==== Frame filter begin ====
// Whether a /zigbeeLogsocket message can be one this driver answers: its clusterId is Time
// (000A) or OTA (0019). A text scan, so the JSON is parsed only for those. Case and spacing
// around the value are not assumed; a false positive only costs a parse.
@CompileStatic
static boolean wantsFrame(String json) {
    if (json == null) return false
    int i = json.indexOf('"clusterId"')
    if (i < 0) return false
    int from = i + 11
    String window = json.substring(from, Math.min(json.length(), from + 10)).toUpperCase()
    return window.contains('000A') || window.contains('0019')
}

// A responder is worth a socket when it is on and has at least one device listed.
@CompileStatic
static boolean responderActive(boolean timeOn, List timeIds, boolean otaOn, List otaIds) {
    return (timeOn && timeIds != null && !timeIds.isEmpty()) || (otaOn && otaIds != null && !otaIds.isEmpty())
}

// An endpoint for an `he raw` command, in the 0x-prefixed hex the platform's own helpers write
// (`he raw 0x<dni> 0x01 0x<ep> ...`). Endpoints are hex: written in decimal, 0x0B would go out as `11`,
// which the hub may read as 0x11.
@CompileStatic
static String rawEp(int ep) {
    return String.format('0x%02X', ep & 0xFF)
}
// ==== Frame filter end ====

void parse(String description) {

    // The only thing reaching parse() on this virtual device is the WebSocket
    // text frame (JSON). Anything else is a hub anomaly and gets dropped.
    String trimmed = description?.trim()
    if (!trimmed?.startsWith('{')) {
        logDebug "parse: ignored non-JSON: ${trimmed?.take(80)}"
        return
    }

    // The hub sends every Zigbee frame; parsing each one costs the hub even when none is answered.
    if (!wantsFrame(trimmed)) return

    Map entry
    try {
        entry = parseJson(trimmed)
    } catch (Exception e) {
        logDebug "parse: JSON error: ${e.message}"
        return
    }

    // Common guards before per-cluster dispatch
    if (entry?.type?.toString() != 'zigbeeRx') return
    if (!entry?.profileId?.toString()?.equalsIgnoreCase('0104')) return
    if (!(entry?.payload instanceof List)) return
    if ((entry.payload as List).size() < 3) return

    String cluster = entry?.clusterId?.toString()?.toUpperCase()
    switch (cluster) {
        case '000A':
            processTimeReadRequest(entry)
            return
        case '0019':
            processOtaQueryNextImageRequest(entry)
            return
        default:
            return
    }
}

// ══════════════════════════════════════════════════════════════════════════
// CLUSTER 0x000A — Time
// ══════════════════════════════════════════════════════════════════════════

private void processTimeReadRequest(Map entry) {
    if (settings?.enableTimeResponder == false) return

    // Opt-in by hub device id. Empty list = respond to nobody (safe default).
    List<String> allowedIds = (cfg().time ?: []) as List<String>
    String entryDeviceId = entry?.deviceId?.toString()
    if (!entryDeviceId) return
    if (!allowedIds.contains(entryDeviceId)) {
        logDebug "Time read from non-allowed device ${entryDeviceId} ignored"
        return
    }

    List<String> rawPayload = (entry.payload as List).collect {
        it.toString().trim().toUpperCase().padLeft(2, '0')
    }

    // Frame control + command check. 0x10 = profile-wide client-to-server DDR;
    // some devices may use 0x00 (DDR clear) — accept both. 0x00 = Read Attributes.
    String fc = rawPayload[0]
    if (fc != '10' && fc != '00') {
        logDebug "Time: unexpected FC 0x${fc} from device ${entryDeviceId} - ignoring"
        return
    }
    if (rawPayload[2] != '00') {
        logDebug "Time: unexpected cmd 0x${rawPayload[2]} from device ${entryDeviceId} - ignoring"
        return
    }

    // ZCL transaction sequence — echoed verbatim. The JSON `sequence` field is the
    // websocket log counter, NOT the ZCL seq.
    String zclSeq = rawPayload[1]

    // Dedup: the WS can re-deliver the same frame within a few ms. 2s window keyed
    // by deviceId+seq+payload covers it without rejecting genuine new reads.
    String sig = "${entryDeviceId}|${zclSeq}|${rawPayload.join(',')}"
    long nowMs = now()
    Map prev = timeRequestDedup.put(entryDeviceId, [sig: sig, ts: nowMs])
    if (prev?.sig == sig && (nowMs - ((prev?.ts ?: 0L) as long)) < 2000L) {
        logDebug "Time: duplicate (dev=${entryDeviceId}, seq=0x${zclSeq}) suppressed"
        return
    }

    // Parse requested attribute IDs (LE 16-bit pairs starting at byte 3)
    List<String> attrBytes = rawPayload.drop(3)
    if (attrBytes.size() % 2 != 0) {
        logDebug "Time: odd attribute byte count ${attrBytes.size()} - ignoring"
        return
    }
    List<Integer> requestedAttrs = []
    for (int i = 0; i < attrBytes.size(); i += 2) {
        requestedAttrs.add(Integer.parseInt(attrBytes[i + 1] + attrBytes[i], 16))
    }

    // Endpoints from the request — response reverses them
    Integer srcEp = Integer.parseInt(entry.sourceEndpoint?.toString() ?: '01', 16)
    Integer dstEp = Integer.parseInt(entry.destinationEndpoint?.toString() ?: '01', 16)

    // Source DNI — entry.id is the integer 16-bit network address
    Integer srcDniInt = (entry.id as Number)?.intValue()
    if (srcDniInt == null) {
        logWarn "Time: missing source DNI in frame from device ${entryDeviceId}"
        return
    }
    String srcDniHex = String.format('%04X', srcDniInt & 0xFFFF)

    List<String> attrHexList = requestedAttrs.collect { String.format('0x%04X', it) }
    String devLabel = entry?.name?.toString() ?: "id=${entryDeviceId}"
    boolean useUnixEpoch = ((cfg().unix ?: []) as List<String>).contains(entryDeviceId)
    String epochTag = useUnixEpoch ? ' [unix-epoch]' : ''
    if (txtEnable) logInfo "<b>Time read</b>${epochTag} from ${devLabel} (dni=0x${srcDniHex}, seq=0x${zclSeq}, attrs=${attrHexList})"

    sendTimeClusterResponse(srcDniHex, zclSeq, requestedAttrs, srcEp, dstEp, useUnixEpoch)
}

// Build the response payload and send `he raw` to the requesting device's DNI.
// Attribute-aware: handles 0x0000-0x0002, 0x0005-0x0009; unknown attrs return UNSUP_ATTRIBUTE.
// useUnixEpoch=true sends 1970-based seconds in time/lastSetTime/validUntilTime and recomputes
// standardTime/localTime around that base. Matches Z2M's customTimeResponse("1970_UTC") mode.
// Use only for firmware known to misinterpret the ZCL Time spec.
private void sendTimeClusterResponse(String srcDniHex, String zclSeq, List<Integer> requestedAttrs,
                                     Integer srcEp, Integer dstEp, boolean useUnixEpoch = false) {
    final long ZIGBEE_EPOCH_OFFSET = 946684800L
    long unixSec  = now().intdiv(1000L)
    long zbUtcSec = unixSec - ZIGBEE_EPOCH_OFFSET
    int  tzOffsetSec = location.timeZone.rawOffset.intdiv(1000)
    int  dstSec      = location.timeZone.inDaylightTime(new Date())
                          ? location.timeZone.getDSTSavings().intdiv(1000) : 0

    // Pick which epoch base the device expects. Spec-compliant = ZigBee 2000.
    long timeBase    = useUnixEpoch ? unixSec : zbUtcSec
    long localSec    = timeBase + tzOffsetSec + dstSec      // attr 0x0007 LocalTime
    long standardSec = timeBase + tzOffsetSec               // attr 0x0006 StandardTime
    long validUntil  = timeBase + 86400L                    // attr 0x0009 ValidUntilTime (24h ahead)

    String tHex        = toLEHex32(timeBase)
    String tzHex       = toLEHex32(tzOffsetSec)
    String dstHex      = toLEHex32(dstSec)
    String localHex    = toLEHex32(localSec)
    String standardHex = toLEHex32(standardSec)
    String validHex    = toLEHex32(validUntil)

    // Response endpoints reverse the request's
    int responseSrcEp = dstEp
    int responseDstEp = srcEp

    // 0x18 = profile-wide | server-to-client | DDR; cmd 0x01 = Read Attributes Response
    StringBuilder sb = new StringBuilder("18 ${zclSeq} 01")
    requestedAttrs.each { Integer attrId ->
        switch (attrId) {
            case 0x0000:                                        // Time (UTCTime, 0xE2)
                sb.append(" 00 00 00 E2 ${tHex}"); break
            case 0x0001:                                        // TimeStatus (BITMAP8, 0x18)
                // 0x0D = Master(bit0) + MasterZoneDst(bit2) + Superseding(bit3)
                // Matches Z2M's timeService baseline. Bit 1 Synchronized stays clear because
                // we ARE the master clock, not synced TO one.
                sb.append(" 01 00 00 18 0D"); break
            case 0x0002:                                        // TimeZone (INT32, 0x2B)
                sb.append(" 02 00 00 2B ${tzHex}"); break
            case 0x0005:                                        // DstShift (INT32, 0x2B)
                sb.append(" 05 00 00 2B ${dstHex}"); break
            case 0x0006:                                        // StandardTime (UINT32, 0x23)
                sb.append(" 06 00 00 23 ${standardHex}"); break
            case 0x0007:                                        // LocalTime (UINT32, 0x23)
                sb.append(" 07 00 00 23 ${localHex}"); break
            case 0x0008:                                        // LastSetTime (UTCTime, 0xE2)
                sb.append(" 08 00 00 E2 ${tHex}"); break
            case 0x0009:                                        // ValidUntilTime (UTCTime, 0xE2)
                sb.append(" 09 00 00 E2 ${validHex}"); break
            // 0x0003 DstStart and 0x0004 DstEnd intentionally fall through to UNSUP_ATTRIBUTE —
            // computing next DST transition needs ZoneRules and no currently-seen device asks
            // for them. Add when a real device requests them.
            default:                                            // status 0x86 UNSUP_ATTRIBUTE
                String le = String.format('%02X %02X', attrId & 0xFF, (attrId >> 8) & 0xFF)
                sb.append(" ${le} 86"); break
        }
    }

    String payload = sb.toString()
    List<String> cmds = ["he raw 0x${srcDniHex} ${rawEp(responseSrcEp)} ${rawEp(responseDstEp)} 0x000A {${payload}} {0x0104}"]
    String epochLabel = useUnixEpoch ? '1970' : '2000'
    logCmd "Time response → 0x${srcDniHex}: seq=0x${zclSeq}, epoch=${epochLabel}, time=${timeBase}, TZ=${tzOffsetSec}s, DST=${dstSec}s"
    logDebug "Time response payload: ${payload}"
    sendHubCommand(new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE))
}

// ══════════════════════════════════════════════════════════════════════════
// CLUSTER 0x0019 — OTA Upgrade (Query Next Image only)
// ══════════════════════════════════════════════════════════════════════════
// Devices with no matching Hubitat-side OTA image will retry Query Next Image
// every few seconds indefinitely (proven on ThirdReality plugs + vibration
// sensors here). Replying NO_IMAGE_AVAILABLE (status 0x98) is the polite
// "stop asking" and pushes the device's next attempt out to its long-poll
// interval (typically 24h). We do NOT implement Image Block (0x03) or
// Upgrade End (0x06) — those only fire after a SUCCESS response, which we
// never send.

private void processOtaQueryNextImageRequest(Map entry) {
    if (settings?.enableOtaResponder == false) return

    List<String> allowedIds = (cfg().ota ?: []) as List<String>
    String entryDeviceId = entry?.deviceId?.toString()
    if (!entryDeviceId) return
    if (!allowedIds.contains(entryDeviceId)) {
        logDebug "OTA from non-allowed device ${entryDeviceId} ignored"
        return
    }

    List<String> rawPayload = (entry.payload as List).collect {
        it.toString().trim().toUpperCase().padLeft(2, '0')
    }
    if (rawPayload.size() < 12) {
        logDebug "OTA: short payload (${rawPayload.size()}) from device ${entryDeviceId} - ignoring"
        return
    }

    // FC bit 0 must be 1 (cluster-specific), bit 3 must be 0 (client→server). DDR bit is don't-care.
    int fcInt
    try { fcInt = Integer.parseInt(rawPayload[0], 16) }
    catch (Exception e) { logDebug "OTA: FC parse error: ${e.message}"; return }
    if ((fcInt & 0x09) != 0x01) {
        logDebug "OTA: unexpected FC 0x${rawPayload[0]} from device ${entryDeviceId} - ignoring"
        return
    }
    String zclSeq = rawPayload[1]
    if (rawPayload[2] != '01') {
        // Only Query Next Image Request (0x01) is handled. Image Block, Upgrade End etc. are ignored.
        logDebug "OTA: cmd 0x${rawPayload[2]} not handled from device ${entryDeviceId}"
        return
    }

    String sig = "0019|${entryDeviceId}|${zclSeq}|${rawPayload.join(',')}"
    long nowMs = now()
    Map prev = otaRequestDedup.put(entryDeviceId, [sig: sig, ts: nowMs])
    if (prev?.sig == sig && (nowMs - ((prev?.ts ?: 0L) as long)) < 2000L) {
        logDebug "OTA: duplicate (dev=${entryDeviceId}, seq=0x${zclSeq}) suppressed"
        return
    }

    Integer srcEp = Integer.parseInt(entry.sourceEndpoint?.toString() ?: '01', 16)
    Integer dstEp = Integer.parseInt(entry.destinationEndpoint?.toString() ?: '01', 16)
    Integer srcDniInt = (entry.id as Number)?.intValue()
    if (srcDniInt == null) {
        logWarn "OTA: missing source DNI in frame from device ${entryDeviceId}"
        return
    }
    String srcDniHex = String.format('%04X', srcDniInt & 0xFFFF)

    // Decode request fields for the info log line (LE encodings)
    String mfrCode = "0x${rawPayload[5]}${rawPayload[4]}"
    String imgType = "0x${rawPayload[7]}${rawPayload[6]}"
    String fileVer = "0x${rawPayload[11]}${rawPayload[10]}${rawPayload[9]}${rawPayload[8]}"

    // LE byte strings from the request — echoed verbatim into the response so the device's
    // round-trip validator (mfr/type/version must match the request) is satisfied.
    String mfrLE  = "${rawPayload[4]} ${rawPayload[5]}"
    String typeLE = "${rawPayload[6]} ${rawPayload[7]}"
    String verLE  = "${rawPayload[8]} ${rawPayload[9]} ${rawPayload[10]} ${rawPayload[11]}"

    String devLabel = entry?.name?.toString() ?: "id=${entryDeviceId}"
    logOta "<b>OTA Query Next Image</b> from ${devLabel} (dni=0x${srcDniHex}, seq=0x${zclSeq}, mfr=${mfrCode}, imgType=${imgType}, fileVer=${fileVer})"

    sendOtaNoImageResponse(srcDniHex, zclSeq, srcEp, dstEp, mfrLE, typeLE, verLE)
}

private void sendOtaNoImageResponse(String srcDniHex, String zclSeq, Integer srcEp, Integer dstEp,
                                     String mfrLE, String typeLE, String verLE) {
    // FC 0x09 = cluster-specific | server-to-client | DDR CLEAR (device sends Default Response)
    // cmd 0x02 = Query Next Image Response; status 0x98 = NO_IMAGE_AVAILABLE.
    // Echo request's mfrCode/imageType/fileVersion; imageSize=0xFFFFFFFF (no image).
    int responseSrcEp = dstEp
    int responseDstEp = srcEp
    String payload = "09 ${zclSeq} 02 98 ${mfrLE} ${typeLE} ${verLE} FF FF FF FF"
    List<String> cmds = ["he raw 0x${srcDniHex} ${rawEp(responseSrcEp)} ${rawEp(responseDstEp)} 0x0019 {${payload}} {0x0104}"]
    logCmd "OTA response → 0x${srcDniHex}: seq=0x${zclSeq}, status=0x98 NO_IMAGE_AVAILABLE"
    logDebug "OTA response payload: ${payload}"
    sendHubCommand(new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE))
}

// ══════════════════════════════════════════════════════════════════════════
// HELPERS
// ══════════════════════════════════════════════════════════════════════════

@CompileStatic
private static List<String> parseAllowedIds(String csv) {
    if (!csv) return []
    return csv.split(',').collect { String it -> it.trim() }.findAll { String it -> it as boolean }
}

@CompileStatic
private static String toLEHex32(long value) {
    long v = value & 0xFFFFFFFFL
    return String.format('%02X %02X %02X %02X',
        (v & 0xFF), ((v >> 8) & 0xFF), ((v >> 16) & 0xFF), ((v >> 24) & 0xFF))
}

void logsOff() {
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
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
