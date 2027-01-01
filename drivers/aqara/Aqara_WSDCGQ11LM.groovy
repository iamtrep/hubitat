// Copyright (c) 2022 Andrew Davison           (BirdsLikeWires, GPL-3.0)
// Copyright (c)      veeceeoh                 (check-in decoder, Apache-2.0)
// Copyright (c) 2022-2026 PJ                  (local modifications, monolithic build)
// SPDX-License-Identifier: GPL-3.0-only

/*
 *  Aqara Weather Sensor WSDCGQ11LM Driver (monolithic build)
 *
 *  Derivative of Andrew Davison's BirdsLikeWires Xiaomi Aqara Temperature and
 *  Humidity Sensor WSDCGQ11LM driver (GPL-3.0):
 *    https://github.com/birdslikewires/hubitat
 *
 *  Built from a locally-modified copy of the upstream sources; the two
 *  BirdsLikeWires libraries the upstream driver depended on are inlined
 *  below — no Hubitat library types required at install time:
 *    - BirdsLikeWires.library v1.17 (8th November 2022)
 *    - BirdsLikeWires.xiaomi  v1.12 (8th November 2022)
 *
 *  The check-in payload decoder (reverseHexString and the FF01 TLV walker in
 *  parseCheckin) was originally incorporated from veeceeoh's WSDCGQ11LM driver (Apache-2.0):
 *    https://github.com/veeceeoh/xiaomi-hubitat
 *  Inline `// Adapted from ...` attribution comments are preserved where
 *  applicable. 
 *
 *  The mesh-recovery pattern (re-bind reporting clusters on disconnect, then
 *  periodically poll readAttribute(0x0000, 0x0004) until the device returns)
 *  was adapted from kkossev's Aqara/Zigbee driver work in the Hubitat
 *  community. Code was rewritten locally — this is idea attribution, not
 *  code derivation.
 *
 *  Licensed under GPL-3.0-only (combined-work license, inherited from the
 *  BirdsLikeWires upstream). This per-file notice overrides the
 *  repo's MIT default. Full license texts:
 *    GPL-3.0:    https://www.gnu.org/licenses/gpl-3.0.html
 *    Apache-2.0: https://www.apache.org/licenses/LICENSE-2.0
 */


metadata {
    definition (
        name: "Aqara Weather Sensor WSDCGQ11LM",
        description: "Aqara Zigbee Temperature/Humidity/Pressure Environmental Sensor Driver - WSDCGQ11LM",
        namespace: "iamtrep",
        author: "pj",
        singleThreaded: true,
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/drivers/aqara/Aqara_WSDCGQ11LM.groovy"
    ) {
        capability "Battery"
        capability "Configuration"
        attribute "healthStatus", "enum", ["online", "offline"]
        capability "PressureMeasurement"
        capability "RelativeHumidityMeasurement"
        capability "Sensor"
        capability "TemperatureMeasurement"
        capability "PushableButton"

        attribute "absoluteHumidity", "number"
        attribute "batteryHealth", "enum", ["ok", "failing"]
        attribute "batteryVoltage", "number"
        attribute "pressureDirection", "string"

        command "startRecovery"
        command "stopRecovery"
        command "resetMeshCounters"
        command "setBatteryReplacementDate"

        fingerprint profileId: "0104", inClusters: "0000,0003,FFFF,0402,0403,0405", outClusters: "0000,0004,FFFF", manufacturer: "LUMI", model: "lumi.weather", deviceJoinName: "WSDCGQ11LM", application: "05"
    }

    preferences {
        input name: "txtEnable",   type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging",           defaultValue: false, submitOnChange: true
        if (debugEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging",       defaultValue: false
        }

        input name: "tempOffset", type: "decimal", title: "Temperature offset", description: "Adjustment in display units (°C or °F)", defaultValue: 0
        input name: "humidityOffset", type: "decimal", title: "Humidity offset", description: "Adjustment in %", defaultValue: 0
        input name: "pressureOffset", type: "decimal", title: "Pressure offset", description: "Adjustment in display units", defaultValue: 0
        input name: "pressureUnits", type: "enum", title: "Pressure units", options: ["kPa", "mbar", "inHg", "mmHg"], defaultValue: "kPa"

        input name: "recoveryMode", type: "enum", title: "Mesh recovery mode", options: ["Disabled", "Slow", "Normal", "Aggressive"], defaultValue: "Normal", description: "How aggressively to probe when check-ins are missed"
    }
}

import groovy.transform.CompileStatic
import groovy.transform.Field
import java.math.RoundingMode

@Field static final String CODE_VERSION = "2.15.10"

// A pending version reconfigure older than this is treated as lost and re-armed.
@Field static final long RECONFIGURE_RETRY_MS = 60000L

@Field static final int REPORT_INTERVAL_MINUTES = 60
@Field static final int CHECK_EVERY_MINUTES = 10
@Field static final int RECOVERY_PROBE_INTERVAL_SECONDS = 120

// CR2032 discharge curve, Z2M "3V_2100" preset (knot voltages in V, percent at knot).
// Piecewise linear; clamped at endpoints. Same curve as XfinityContactSensor.
@Field static final double[] constBatteryCurveV   = [2.10d, 2.44d, 2.74d, 2.90d, 3.00d] as double[]
@Field static final double[] constBatteryCurvePct = [ 0.0d,  6.0d, 18.0d, 42.0d, 100.0d] as double[]

// Monotonic EMA on battery voltage. The smoothed value never rises (cells discharge,
// they don't charge) except on a big jump (>= constBatteryBigJumpV) which we treat as a
// battery replacement and snap the smoothed value to the new raw voltage.
@Field static final double constBatteryEmaAlpha = 0.30d
@Field static final double constBatteryBigJumpV = 0.15d

// A failing battery makes the sensor restart over and over, often while its voltage still reads
// well. The sensor counts its restarts (FF01 tag 0x05) and the driver looks at the rise per day.
// Seen on two failing sensors: 20 to 165 a day; on healthy ones: 0, with single jumps of up to
// 20 when a sensor is moved or re-paired, hence several days in a row.
@Field static final int BATTERY_FAILING_RESTARTS_PER_DAY = 10
@Field static final int BATTERY_HEALTH_DAYS = 3
@Field static final long DAY_MS = 86400000L

// checkHealth() treats the device as offline if its last message is older
// than 2 report intervals + a 20-minute slack window (covers one missed
// report plus jitter). After a hub reboot we wait HUB_REBOOT_ALLOWANCE_MINUTES
// for the device to re-announce before declaring it offline.
@Field static final int HEALTH_TIMEOUT_SLACK_MINUTES = 20
@Field static final int HUB_REBOOT_ALLOWANCE_MINUTES = 20

// Plausibility bounds on raw readings, checked before unit conversion and offsets.
// Out-of-range values (including the ZCL "invalid" sentinels) are dropped.
@Field static final BigDecimal TEMPERATURE_MIN_C = -50
@Field static final BigDecimal TEMPERATURE_MAX_C = 100
@Field static final int PRESSURE_MIN_HPA = 500
@Field static final int PRESSURE_MAX_HPA = 1100

@Field static final Random RANDOM = new Random()


// ─── Lifecycle ─────────────────────────────────────────────────────────────

void installed() {
    // Runs once at pairing/install. Route through initialize() so install
    // and updated paths converge.
    logCfg "Installed"
    state.clear()
    initialize()
}

void initialize() {
    // Idempotent setup — entered from installed(), updated(), and runInMillis on
    // version-change. Does NOT issue device-side Zigbee reporting (that's configure()).

    // safety-lint:ok unschedule-kills-timers — recovery stops here on purpose; checkHealth restarts it
    unschedule()
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
    state.recoveryActive = false

    // Seed to install/upgrade time so the normal "overdue" grace window
    // applies cleanly even if the device has never spoken — without it,
    // checkHealth() can never flip offline and recovery never engages.
    if (!state.lastMessageMillis) state.lastMessageMillis = new Date().time

    if (device.currentValue("healthStatus") != "online") sendEvent(name: "healthStatus", value: "online", isStateChange: false)

    if (device.currentValue("batteryHealth") == null) sendEvent(name: "batteryHealth", value: "ok", isStateChange: false)

    // Schedule health checking with random jitter so multiple devices don't stampede.
    int randomSixty = RANDOM.nextInt(60)
    schedule("${randomSixty} 0/${CHECK_EVERY_MINUTES} * * * ? *", "checkHealth")

    updateDataValue("driver", CODE_VERSION)
    sendEvent(name: "numberOfButtons", value: 1, isStateChange: false)

    state.remove("reconfigurePending")
    state.remove("reconfigurePendingAt")

    // Drop legacy state keys — FF01 tags 0x05/0x06 were misnamed RSSI/LQI in
    // an earlier driver version (see parseCheckin header for the corrected
    // semantics).
    state.remove("RSSI")
    state.remove("LQI")

    logCfg "Initialized."
}

void updated() {
    // Runs when preferences are saved. initialize() re-converges and arms log-off.
    logCfg "Preferences Updated"
    logCfg "Info Logging:  ${txtEnable}"
    logCfg "Debug Logging: ${debugEnable}"
    logCfg "Trace Logging: ${traceEnable}"

    initialize()
}

void deviceTypeUpdated() {
    logDebug "driver change detected"
    configure()
}

void configure() {
    // Required by the Configuration capability. WSDCGQ11LM sets up its own
    // reporting at pairing time — no zigbee.configureReporting needed here.
    logCfg "Configuring."
    initialize()
}

void runVersionReconfigure() {
    // runInMillis target — lets parse() return immediately so the reconfigure
    // runs on a fresh dispatch instead of inside the inbound frame's handler.
    // A second frame can queue this twice before the first run records the new
    // version; the later run finds nothing to do.
    if (getDeviceDataByName('driver') == CODE_VERSION) return
    logVer "Driver upgraded from ${getDeviceDataByName('driver')} to ${CODE_VERSION}, reconfiguring."
    initialize()
}

// ─── Capability commands ───────────────────────────────────────────────────

void push(Integer buttonId) {
    sendEvent(name: "pushed", value: buttonId, isStateChange: true)
}

void resetMeshCounters() {
    state.notPresentCounter = 0
    state.restoredCounter = 0
    logCmd("Mesh counters reset")
}

void setBatteryReplacementDate(Date date = null) {
    if (date == null) date = new Date()
    String dateStr = date.format('yyyy-MM-dd')
    device.updateDataValue("batteryReplacementDate", dateStr)
    logCmd("Battery replacement date set to ${dateStr}")
    resetBatteryHealth()
}

// ─── Health monitoring ─────────────────────────────────────────────────────

void checkHealth() {
    long millisElapsed = new Date().time - state.lastMessageMillis
    long timeoutMillis = (REPORT_INTERVAL_MINUTES * 2 + HEALTH_TIMEOUT_SLACK_MINUTES) * 60000L
    long secondsElapsed = millisElapsed.intdiv(1000)
    long hubUptime = location.hub.uptime

    if (millisElapsed <= timeoutMillis) {
        // Device is reporting on schedule. updateHealthStatus() in parse() has
        // already flipped healthStatus to "online", so nothing to do here.
        logSched("Health : Last message ${secondsElapsed} seconds ago.")
        logTrace("checkHealth() : elapsed=${millisElapsed}ms, timeout=${timeoutMillis}ms")
        return
    }

    if (hubUptime <= HUB_REBOOT_ALLOWANCE_MINUTES * 60) {
        logSched("Health : Ignoring overdue reports for ${HUB_REBOOT_ALLOWANCE_MINUTES} minutes after hub reboot (uptime ${hubUptime}s).")
        return
    }

    if (device.currentValue("healthStatus") != "offline") {
        sendEvent(name: "healthStatus", value: "offline")
        state.notPresentCounter = ((state.notPresentCounter ?: 0) as int) + 1
    }
    logWarn("Health : Offline. Last message ${secondsElapsed} seconds ago.")
    logTrace("checkHealth() : elapsed=${millisElapsed}ms, timeout=${timeoutMillis}ms")
    tryAutoRecovery()
}

private void updateHealthStatus() {
    long millisNow = new Date().time
    state.lastMessageMillis = millisNow
    if (device.currentValue("healthStatus") != "online") {
        sendEvent(name: "healthStatus", value: "online")
        int rc = ((state.restoredCounter ?: 0) as int) + 1
        state.restoredCounter = rc
        logInfo("Health : Online (${rc} total recoveries)")
    }

    if (state.recoveryActive) {
        unschedule("recoveryProbe")
        state.recoveryActive = false
        logInfo("Recovery : Device returned, stopping probes")
    }
}

// ─── Mesh recovery ─────────────────────────────────────────────────────────

private void tryAutoRecovery() {
    // Automatic path from checkHealth() — respects the user's recoveryMode
    // preference and won't double-start an already-active probe loop.
    String mode = recoveryMode ?: "Normal"
    if (mode == "Disabled") return
    // A probe loop whose last probe is long overdue was lost and no longer counts as active (ARCHITECTURE.md,
    // Shared hub resources, rule 7).
    if (state.recoveryActive && !probeLoopStale(state.lastProbeAt as Long, now(), recoveryIntervalForMode())) return

    int intervalSeconds = recoveryIntervalForMode()

    state.recoveryActive = true
    state.lastProbeAt = now()
    logInfo("Recovery : Starting ${mode} mode (every ${intervalSeconds}s)")
    rebindClusters()
    runIn(intervalSeconds, "recoveryProbe", [misfire: "ignore"])
}

void startRecovery() {
    // Manual command — bypasses the Disabled-mode and recoveryActive guards
    // so the user can kick a stuck sensor regardless of preference state.
    unschedule("recoveryProbe")
    int intervalSeconds = (recoveryMode ?: "Normal") == "Disabled" ? RECOVERY_PROBE_INTERVAL_SECONDS : recoveryIntervalForMode()
    state.recoveryActive = true
    state.lastProbeAt = now()
    logInfo("Recovery : Manual start (probing every ${intervalSeconds}s)")
    rebindClusters()
    sendZigbeeCommands(zigbee.readAttribute(0x0000, 0x0004))
    runIn(intervalSeconds, "recoveryProbe", [misfire: "ignore"])
}

void stopRecovery() {
    unschedule("recoveryProbe")
    state.recoveryActive = false
    logInfo("Recovery : Stopped")
}

void recoveryProbe() {
    // No early-exit check here — updateHealthStatus() unschedules this when a
    // frame arrives. Using healthStatus as a stop signal is unreliable for
    // devices that were silent at install (it stays at the seeded "online").
    state.lastProbeAt = now()
    logCmd("Recovery : Sending probe (readAttribute 0x0000/0x0004)")
    sendZigbeeCommands(zigbee.readAttribute(0x0000, 0x0004))
    runIn(recoveryIntervalForMode(), "recoveryProbe", [misfire: "ignore"])
}

// Stale when the last probe is older than two intervals plus 5 min; no recorded probe counts as stale.
static boolean probeLoopStale(Long lastProbeAt, long nowMs, int intervalSeconds) {
    return lastProbeAt == null || nowMs - lastProbeAt > 2000L * intervalSeconds + 300000L
}

private int recoveryIntervalForMode() {
    switch (recoveryMode ?: "Normal") {
        case "Slow":       return 180
        case "Aggressive": return 30
        default:           return RECOVERY_PROBE_INTERVAL_SECONDS  // Normal
    }
}

private void rebindClusters() {
    logCfg("Recovery : Re-binding reporting clusters")
    List<String> cmds = []
    cmds += "zdo bind 0x${device.deviceNetworkId} 0x01 0x01 0x0000 {${device.zigbeeId}} {}"
    cmds += "zdo bind 0x${device.deviceNetworkId} 0x01 0x01 0x0402 {${device.zigbeeId}} {}"
    cmds += "zdo bind 0x${device.deviceNetworkId} 0x01 0x01 0x0403 {${device.zigbeeId}} {}"
    cmds += "zdo bind 0x${device.deviceNetworkId} 0x01 0x01 0x0405 {${device.zigbeeId}} {}"
    sendZigbeeCommands(cmds)
}

// ─── Zigbee message pipeline ───────────────────────────────────────────────

void parse(String description) {
    updateHealthStatus()
    runVersionCheck()

    // --- Xiaomi check-in (cluster 0x0000 attr 0xFF01) is delivered in a
    // non-ZCL description format. Slice it and hand off to the check-in decoder.
    if (description?.contains("attrId: FF01")) {
        Map xiaomiMap = description.split(', ').collectEntries { String entry ->
            String[] pair = entry.split(': ')
            [(pair.first()): pair.last()]
        }
        logRx "Parse (Xiaomi check-in): ${xiaomiMap}"
        parseCheckin(xiaomiMap)

        Date now = new Date()

        // Re-bind if previous check-in was overdue (>90 min gap)
        if (state.lastCheckinMillis) {
            long millisSinceLastCheckin = now.time - state.lastCheckinMillis
            if (millisSinceLastCheckin > 90 * 60 * 1000) {
                logInfo "Recovery : Check-in was ${millisSinceLastCheckin.intdiv(60000)} min overdue, re-binding clusters"
                rebindClusters()
            }
        }
        String updateTime = now.toLocaleString()
        state.lastCheckinMillis = now.time
        state.lastCheckin = updateTime
        state.lastUpdate  = updateTime
        return
    }

    // --- Standard ZCL paths
    Map descMap = zigbee.parseDescriptionAsMap(description)
    if (!descMap) {
        logError "Parse : Failed to interpret description: ${description}"
        return
    }

    logRx "Parse: ${descMap}"

    // ZDO command (profile 0x0000) — bind responses, mgmt responses, etc.
    if (descMap.profileId == "0000") {
        logTrace "Unhandled ZDO command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}"
        return
    }

    // ZHA global command (profile 0x0104, no attrId) — Configure Reporting Response etc.
    if (descMap.profileId == "0104" && descMap.attrId == null) {
        logTrace "Unhandled ZHA global command: cluster=${descMap.clusterId} command=${descMap.command} value=${descMap.value} data=${descMap.data}"
        return
    }

    // IAS Zone — WSDCGQ11LM does not use IAS, log if any frame appears.
    if (descMap.clusterId == "0500") {
        logRx "IAS Zone message (unexpected for this device): ${descMap}"
        return
    }

    // Pressure frames carry MeasuredValue, Scale and ScaledValue together;
    // read them as one reading so the frame yields a single pressure event.
    if (descMap.cluster == "0403" && descMap.attrId != null) {
        parsePressureReport(descMap)
        state.lastUpdate = new Date().toLocaleString()
        return
    }

    // Attribute report — primary + every entry in additionalAttrs.
    if (descMap.attrId != null) {
        parseAttributeReport(descMap)
        descMap.additionalAttrs?.each { Map extra ->
            parseAttributeReport(descMap + extra)
        }
        state.lastUpdate = new Date().toLocaleString()
        return
    }

    logTrace "Unhandled message: ${descMap}"
}

private void runVersionCheck() {
    // Auto-reconfigure after a publishCode push (which doesn't fire updated()
    // on the receiving hub). The pending timestamp keeps a burst of frames from
    // scheduling twice, and expires so a lost callback re-arms on a later frame.
    if (getDeviceDataByName('driver') == CODE_VERSION) return
    Long pendingAt = state.reconfigurePendingAt as Long
    if (pendingAt != null && now() - pendingAt < RECONFIGURE_RETRY_MS) return
    state.reconfigurePendingAt = now()
    runInMillis(100, "runVersionReconfigure")
}

/*
 * Xiaomi/Aqara 0xFF01 check-in payload (cluster 0x0000 attribute 0xFF01)
 * ─────────────────────────────────────────────────────────────────────
 * The hex value carried by the FF01 attribute is a length-prefixed sequence
 * of TLV records:
 *
 *     [len][tag][type][value(little-endian)][tag][type][value]...
 *      1B   1B   1B    DataType.getLength(type) bytes
 *
 *   • len     — UINT8 byte count of everything that follows. Skipped.
 *   • tag     — 1-byte Xiaomi-proprietary attribute id (see table below).
 *   • type    — 1-byte ZCL data type; DataType.getLength() returns the value
 *               width in bytes (null for variable-length, which we abort on).
 *   • value   — little-endian; reverseHexString() flips to big-endian for parse.
 *
 * Two delivery paths, which disagree on the length-prefix byte:
 *   - Hourly check-in: FF01 is the primary attribute and arrives via parse()'s
 *     string branch with the length prefix intact -> parseCheckin().
 *   - Button press: FF01 rides as an additionalAttr of a 0x0005 report; the
 *     platform hands it over as text with the prefix stripped, so
 *     parseCheckinFromMap() converts it to hex and re-adds a placeholder
 *     byte before delegating to parseCheckin().
 *
 * Tag table for lumi.weather (WSDCGQ11LM). Tags 0x64+ are reused across the
 * lumi.* family for different sensors — do not copy this table verbatim into
 * a sibling driver; cross-check Z2M's lumi.ts numericAttributes2Payload first.
 *
 *   0x01  battery voltage (mV, UINT16)
 *   0x03  device chip temperature (°C, INT8; internal NCP, not the sensor)
 *   0x04  unknown (present in every payload — purpose undocumented)
 *   0x05  power_outage_count (UINT16) — community drivers mislabel as RSSI dB
 *   0x06  Xiaomi proprietary cumulative counter (UINT40, model-specific) —
 *         Z2M calls this trigger_count on some models, unconfirmed for
 *         lumi.weather; community drivers mislabel as LQI
 *   0x07–0x09, 0x0B–0x0C  unknown
 *   0x0A  Zigbee parent DNI (network identifier)
 *   0x64  temperature (°C ×100)
 *   0x65  relative humidity (% ×100)
 *   0x66  atmospheric pressure (Pa)
 *
 * Authoritative reference for the corrected 0x05 / 0x06 semantics:
 *   zigbee-herdsman-converters/src/lib/lumi.ts (numericAttributes2Payload).
 */
private void parseCheckin(Map map) {
    String hexString = map.value
    int strLength = hexString.size()

    logInfo("Check-in message.")
    logRx("parseCheckin : ${strLength}-char payload")

    if (strLength <= 20) {
        logRx("parseCheckin : payload too short to carry sensor data")
        return
    }

    int strPosition = 2  // Skip the length-prefix byte.
    BigDecimal frameTemperature = null  // temperature decoded from this frame, for absolute humidity

    while (strPosition < strLength) {
        int dataTag  = Integer.parseInt(hexString.substring(strPosition,     strPosition + 2), 16)
        int dataType = Integer.parseInt(hexString.substring(strPosition + 2, strPosition + 4), 16)
        strPosition += 4

        Integer dataLength = DataType.getLength(dataType)
        if (dataLength == null || dataLength == -1 || dataLength == 0) {
            logRx("Unsupported dataType 0x${Integer.toHexString(dataType)} for tag 0x${Integer.toHexString(dataTag)} (length=${dataLength})")
            return
        }

        int payloadEnd = strPosition + dataLength * 2
        if (payloadEnd > strLength) {
            logRx("Ran out of bytes mid-record at tag 0x${Integer.toHexString(dataTag)}")
            return
        }

        String dataPayload = reverseHexString(hexString.substring(strPosition, payloadEnd))
        strPosition = payloadEnd

        String tagDebug = "tag 0x${Integer.toHexString(dataTag)} type 0x${Integer.toHexString(dataType)} payload ${dataPayload}"

        switch (dataTag) {
            case 0x01:
                logTrace("$tagDebug (battery voltage)")
                parseBattery(dataPayload, 1000)
                break
            case 0x03:
                long chipTemp = parseCheckinInt(dataPayload, dataType)
                logRx("$tagDebug (chip temperature ${chipTemp}°C)")
                state.chipTemperature = chipTemp
                break
            case 0x05:
                long powerOutageCount = parseCheckinInt(dataPayload, dataType)
                logTrace("$tagDebug (power_outage_count ${powerOutageCount})")
                state.powerOutageCount = powerOutageCount
                updateBatteryHealth(powerOutageCount)
                break
            case 0x06:
                long tag06 = parseCheckinInt(dataPayload, dataType)
                logTrace("$tagDebug (proprietary counter ${tag06})")
                state.proprietaryCounter06 = tag06
                break
            case 0x0A:
                logTrace("$tagDebug (Zigbee parent DNI)")
                state.zigbeeParentDNI = dataPayload
                break
            case 0x64:
                logTrace("$tagDebug (temperature)")
                frameTemperature = parseTemperature(dataPayload)
                break
            case 0x65:
                logTrace("$tagDebug (humidity)")
                parseHumidity(dataPayload, frameTemperature)
                break
            case 0x66:
                logTrace("$tagDebug (pressure)")
                parsePressure(dataPayload, true)
                break
            case 0x04: case 0x07: case 0x08: case 0x09: case 0x0B: case 0x0C:
                logTrace("$tagDebug (known unhandled)")
                break
            default:
                logRx("$tagDebug (unexpected tag)")
        }
    }
}

private void parseCheckinFromMap(Map map) {
    // FF01 bundled with a button-press 0x0005 frame. zigbee.parseDescriptionAsMap()
    // hands a char-string additionalAttr over as text, one Latin-1 character per
    // byte, with the length prefix stripped. Turn it back into hex (a value that
    // is already hex is kept) and prepend a placeholder byte for parseCheckin()'s
    // strPosition = 2 skip.
    String value = map.value
    if (!value) { logRx("FF01(map): empty value"); return }
    String hex = (value ==~ /[0-9a-fA-F]+/) ? value : value.collect { String ch -> String.format("%02X", (int) ch.charAt(0)) }.join("")
    logRx("FF01 via additionalAttr (button frame): ${hex}")
    parseCheckin([value: "00" + hex])
}

private void parseAttributeReport(Map map) {
    logTrace("parseAttributeReport() : ${map}")

    // For the temp/humidity clusters only attr 0x0000 (MeasuredValue) carries
    // the sensor reading. Pressure (0x0403) frames go to parsePressureReport().
    if ((map.cluster == "0402" || map.cluster == "0403" || map.cluster == "0405") && map.attrId != "0000") {
        logRx("parseAttributeReport() : ignoring cluster ${map.cluster} metadata attrId=${map.attrId} value=${map.value}")
        return
    }

    // descMap.value from parseDescriptionAsMap is already big-endian — the
    // platform flips the LE wire bytes for us. Pass straight through.
    switch (map.cluster) {
        case "0402":
            parseTemperature(map.value)
            return
        case "0403":
            parsePressure(map.value)
            return
        case "0405":
            parseHumidity(map.value)
            return
        case "0000":
            parseBasic(map)
            return
    }
    logUnhandledMessage(map)
}

private void parseBasic(Map map) {
    // ZCL Basic cluster (0x0000) attribute reports. attrId 0x0005 is the
    // standard ZCL ModelIdentifier. On the sibling MCCGQ11LM a reset-button
    // press sends it bundled with an FF01 check-in (attrId 0xFF01, routed to
    // parseCheckinFromMap), and that bundle is what counts as a press here.
    // A WSDCGQ11LM press instead sends an FF01 check-in and then, in a second
    // frame, a report of 0x0005 alone; that report is the press. A rejoin
    // sends 0x0005 + 0x0001 (ApplicationVersion) and is not a press.

    String value = map.value
    String encoding = map.encoding
    switch (map.attrId) {
        case "0001":  // ApplicationVersion (UINT8)
            int appVersion = Integer.parseInt(value, 16)
            updateDataValue("applicationVersion", appVersion.toString())
            logRx("ApplicationVersion : ${appVersion}")
            break
        case "0004":  // ManufacturerName (Character String)
            String mfg = hexToText(value)
            if (mfg) {
                updateDataValue("manufacturer", mfg)
                logRx("ManufacturerName : ${mfg}")
            }
            break
        case "0005":  // ModelIdentifier + Xiaomi button-press quirk — see comment above.
            if (encoding == "42") {
                String model = hexToText(value)
                if (model) {
                    updateDataValue("model", model)
                    logRx("ModelIdentifier : ${model}")
                }
            }
            if (map.additionalAttrs?.any { Map extra -> extra.attrId == "FF01" }) {
                logInfo("Trigger : Button pressed (0x0005 + FF01)")
                sendEvent(name: "pushed", value: 1, isStateChange: true)
            } else if (map.command == "0A" && map.additionalAttrs == null) {
                // additionalAttrs is absent only when nothing follows the model
                // string. The rejoin frame's trailing 0x0001 record is too short
                // for the platform to decode, which leaves an empty list.
                logInfo("Trigger : Button pressed (0x0005 alone)")
                sendEvent(name: "pushed", value: 1, isStateChange: true)
            } else {
                logRx("Basic 0x0005 with other attributes or in a read response — no button event")
            }
            break
        case "4000":  // SWBuildID (Character String)
            String sw = hexToText(value)
            if (sw) {
                updateDataValue("softwareBuildId", sw)
                logRx("SWBuildID : ${sw}")
            }
            break
        case "FF01":  // Bundled check-in TLV (see the parseCheckin header)
            parseCheckinFromMap(map)
            break
        default:
            logRx("Basic cluster : unhandled attrId=${map.attrId} encoding=${encoding} value=${value}")
    }
}

private void logUnhandledMessage(Map map) {
    // Fallthrough logger: messages that didn't match a handled cluster above.
    // Known ZDO/ZHA admin responses are logged at debug; anything else is a
    // genuinely-unknown frame and gets a warn that asks the user to report it.

    if (map.cluster == null && map.clusterId == null) {
        logRx("Skipped : Empty Message")
        return
    }

    switch (map.clusterId) {
        case "0001":
            logRx("Skipped : Power Configuration Response"); return
        case "0006":
            logRx("Skipped : Match Descriptor Request"); return
        case "0013":
            logRx("Skipped : Device Announce Broadcast"); return
        case "0400":
            logRx("Skipped : Illuminance Response"); return
        case "8004":
            logRx("Skipped : Simple Descriptor Response"); return
        case "8005":
            logRx("Skipped : Active End Point Response"); return
        case "8021":
            logRx("Skipped : Bind Response"); return
    }

    String dataCount = (map.data != null) ? "${map.data.size()} bytes of " : ""
    logWarn("UNKNOWN DATA - Please report these messages to the developer.")
    logWarn("Received : endpoint: ${map.endpoint}, cluster: ${map.cluster}, clusterId: ${map.clusterId}, attrId: ${map.attrId}, command: ${map.command} with value: ${map.value} and ${dataCount}data: ${map.data}")
    logTrace("Full message map : ${map}")
}

// ─── Sensor value processors ───────────────────────────────────────────────

// Returns the temperature it sent (display scale, offset applied), or null when
// the reading was rejected.
private BigDecimal parseTemperature(String temperatureFlippedHex) {
    BigDecimal temperature = BigDecimal.valueOf(hexStrToSignedInt(temperatureFlippedHex)) / 100

    logTrace("temperature : ${temperature} from hex value ${temperatureFlippedHex}")

    // Raw °C check, before conversion and offset. Also drops the ZCL invalid
    // marker 0x8000 (-327.68 °C).
    if (temperature < TEMPERATURE_MIN_C || temperature > TEMPERATURE_MAX_C) {
        logWarn("Temperature : Raw value of ${temperature}°C is out of range. Watch out for batteries failing on this device.")
        return null
    }

    String temperatureScale = location.temperatureScale
    if (temperatureScale == "F") {
        temperature = (temperature * 1.8) + 32
    }

    if (tempOffset) {
        temperature = temperature + tempOffset
    }

    BigDecimal rounded = temperature.setScale(1, RoundingMode.HALF_UP)
    logInfo("Temperature : ${rounded} °${temperatureScale}")
    sendEvent(name: "temperature", value: rounded, unit: "${temperatureScale}")
    return rounded
}

// freshTemperature is the temperature decoded in the same frame, if any: the
// attribute read-back right after sendEvent can still return the old value.
private void parseHumidity(String humidityFlippedHex, BigDecimal freshTemperature = null) {
    BigDecimal humidity = BigDecimal.valueOf(hexStrToSignedInt(humidityFlippedHex)) / 100

    logTrace("humidity : ${humidity} from hex value ${humidityFlippedHex}")

    // Check the raw reading (also drops the 0xFFFF invalid marker), then apply
    // the offset and clamp so an offset can't discard a valid reading.
    if (humidity > 100 || humidity < 0) {
        logWarn("Humidity : Raw value of ${humidity} is out of bounds. Watch out for batteries failing on this device.")
        return
    }

    if (humidityOffset) {
        humidity = humidity + humidityOffset
        if (humidity > 100) humidity = 100
        if (humidity < 0) humidity = 0
    }

    BigDecimal humidityRounded = humidity.setScale(1, RoundingMode.HALF_UP)
    logInfo("Humidity (Relative) : ${humidityRounded} %")
    sendEvent(name: "humidity", value: humidityRounded, unit: "%")

    // != null, not ?: — a 0.0 reading is falsy in Groovy.
    BigDecimal lastTemperature = freshTemperature != null ? freshTemperature : device.currentValue("temperature")?.toBigDecimal()
    if (lastTemperature == null) {
        // First check-in or first humidity report before any temperature has
        // landed — skip absoluteHumidity rather than emit a 0°C-based value.
        logRx("Skipping absoluteHumidity (no temperature reading yet)")
        return
    }

    String temperatureScale = location.temperatureScale
    if (temperatureScale == "F") {
        lastTemperature = (lastTemperature - 32) / 1.8
    }

    // Magnus-Tetens approximation for absolute humidity (g/m³); constants from
    // Sonntag (1990). RH is in %, lastTemperature in °C.
    BigDecimal numerator = (6.112 * Math.exp((17.67 * lastTemperature) / (lastTemperature + 243.5)) * humidity * 2.1674)
    BigDecimal denominator = lastTemperature + 273.15
    BigDecimal absoluteHumidity = (numerator / denominator).setScale(1, RoundingMode.HALF_UP)

    String cubedChar = String.valueOf((char)(179))
    logInfo("Humidity (Absolute) : ${absoluteHumidity} g/m${cubedChar}")
    sendEvent(name: "absoluteHumidity", value: absoluteHumidity, unit: "g/m${cubedChar}")
}

private void parsePressureReport(Map descMap) {
    // lumi.weather sends MeasuredValue (0x0000, INT16) truncated to whole hPa,
    // plus ScaledValue (0x0010, INT16) and Scale (0x0014, INT8, "FF" = -1)
    // carrying 0.1 hPa. Prefer ScaledValue: the whole-hPa value disagrees with
    // the Pa value in the hourly check-in and flips pressureDirection.
    // Scale is two hex chars, so it must not go through hexStrToSignedInt's
    // 4-hex path. Conversion follows zigbee2mqtt's fz.pressure:
    // Pa = ScaledValue / 10^Scale.
    Map<String, String> attrs = [:]
    ([descMap] + (descMap.additionalAttrs ?: [])).each { Map a -> attrs[a.attrId as String] = a.value as String }
    logTrace("parsePressureReport() : ${attrs}")

    String scaledHex = attrs["0010"]
    String scaleHex = attrs["0014"]
    if (scaledHex && scaleHex) {
        int scaledValue = hexStrToSignedInt(scaledHex)
        if (scaledValue != -32768) {
            int scale = (byte) Integer.parseInt(scaleHex, 16)
            emitPressure(BigDecimal.valueOf(scaledValue).scaleByPowerOfTen(-scale), "ScaledValue ${scaledHex} Scale ${scaleHex}")
            return
        }
        logWarn("Pressure : Device reported the ZCL invalid ScaledValue (0x8000), using MeasuredValue.")
    }
    if (attrs["0000"]) {
        parsePressure(attrs["0000"])
    } else {
        logRx("parsePressureReport() : no usable pressure attribute in ${attrs}")
    }
}

private void parsePressure(String pressureFlippedHex, boolean checkin = false) {
    int rawPressure = hexStrToSignedInt(pressureFlippedHex)
    if (!checkin && rawPressure == -32768) {
        logWarn("Pressure : Device reported the ZCL invalid value (0x8000), skipping.")
        return
    }
    // Cluster 0x0403 MeasuredValue is in units of 0.1 kPa (= hPa) per ZCL.
    // Check-in blob value is already in Pa.
    emitPressure(BigDecimal.valueOf(checkin ? rawPressure : rawPressure * 100), "hex value ${pressureFlippedHex}")
}

private void emitPressure(BigDecimal pressurePa, String source) {
    BigDecimal pressureHpa = pressurePa / 100
    if (pressureHpa < PRESSURE_MIN_HPA || pressureHpa > PRESSURE_MAX_HPA) {
        logWarn("Pressure : Raw value of ${pressureHpa} hPa is out of range, skipping. Watch out for batteries failing on this device.")
        return
    }

    // Convert Pa to display unit
    String unit = pressureUnits ?: "kPa"
    BigDecimal pressure
    switch (unit) {
        case "mbar":
            pressure = (pressurePa / 100).setScale(1, RoundingMode.HALF_UP)
            break
        case "inHg":
            pressure = ((pressurePa / 100) * 0.0295300).setScale(2, RoundingMode.HALF_UP)
            break
        case "mmHg":
            pressure = ((pressurePa / 100) * 0.750062).setScale(1, RoundingMode.HALF_UP)
            break
        default: // kPa
            unit = "kPa"
            pressure = (pressurePa / 1000).setScale(1, RoundingMode.HALF_UP)
            break
    }

    if (pressureOffset) {
        pressure = pressure + pressureOffset
    }

    BigDecimal lastPressure = device.currentState("pressure")?.value?.toBigDecimal()
    String pressureDirection = lastPressure == null
        ? "steady"
        : ["falling", "steady", "rising"][(pressure <=> lastPressure) + 1]

    logTrace("pressure : ${pressure} from ${source}")
    logInfo("Pressure : ${pressure} ${unit} (${pressureDirection})")
    sendEvent(name: "pressure", value: pressure, unit: unit)
    sendEvent(name: "pressureDirection", value: pressureDirection)
}

@CompileStatic
private static int batteryPctFromVoltage(double voltage, double[] curveV, double[] curvePct) {
    int n = curveV.length
    if (voltage <= curveV[0]) return 0
    if (voltage >= curveV[n - 1]) return 100
    for (int i = 1; i < n; i++) {
        if (voltage <= curveV[i]) {
            double vLo = curveV[i - 1]
            double vHi = curveV[i]
            double pLo = curvePct[i - 1]
            double pHi = curvePct[i]
            double pct = pLo + (voltage - vLo) * (pHi - pLo) / (vHi - vLo)
            return (int) Math.round(pct)
        }
    }
    return 100
}

private void parseBattery(String batteryVoltageHex, int batteryVoltageDivisor) {
    logTrace("batteryVoltageHex : ${batteryVoltageHex}")

    int rawMv = zigbee.convertHexToInt(batteryVoltageHex)
    logRx("batteryVoltage raw value : ${rawMv}")

    double voltage = ((double) rawMv) / batteryVoltageDivisor
    BigDecimal voltageRounded = BigDecimal.valueOf(voltage).setScale(2, RoundingMode.HALF_UP)
    sendEvent(name: "batteryVoltage", value: voltageRounded, unit: "V")
    logRx("batteryVoltage : ${voltageRounded}")

    Double prevSmoothed = (state.smoothedBatteryVoltage instanceof Number) ?
        ((Number) state.smoothedBatteryVoltage).doubleValue() : null
    double smoothed
    String emaAction
    if (prevSmoothed == null) {
        smoothed = voltage
        emaAction = "init"
    } else if (voltage - prevSmoothed >= constBatteryBigJumpV) {
        smoothed = voltage
        emaAction = "snap-up"
        Date now = new Date()
        setBatteryReplacementDate(now)
        device.updateDataValue("batteryReplacementDetected",
            "auto: V_prev=${String.format('%.2f', prevSmoothed)} → V_new=${String.format('%.2f', voltage)} @ ${now.format('yyyy-MM-dd HH:mm:ss zzz')}")
        logInfo("Battery replacement detected: ${String.format('%.2f', prevSmoothed)}V → ${String.format('%.2f', voltage)}V")
    } else if (voltage < prevSmoothed) {
        smoothed = constBatteryEmaAlpha * voltage + (1.0d - constBatteryEmaAlpha) * prevSmoothed
        emaAction = "down"
    } else {
        smoothed = prevSmoothed
        emaAction = "hold"
    }
    state.smoothedBatteryVoltage = smoothed

    int batteryPct = batteryPctFromVoltage(smoothed, constBatteryCurveV, constBatteryCurvePct)

    String desc = "$batteryPct% (${voltageRounded}V, smoothed ${String.format('%.3f', smoothed)}V, EMA ${emaAction})"
    if (batteryPct > 20) {
        logInfo("Battery : ${desc}")
    } else {
        logWarn("Battery : ${desc}")
    }

    sendEvent(name: "battery", value: batteryPct, unit: "%")
    state.batteryStatus = batteryPct > 0 ? "discharging" : "exhausted"
}

// ─── Battery health ────────────────────────────────────────────────────────

/** Once a day, turn the rise of the sensor's restart count into batteryHealth. */
private void updateBatteryHealth(long count) {
    long now = new Date().time
    Long since = state.restartsSince as Long
    Long base = state.restartsBase as Long
    if (since == null || base == null || count < base) {   // first check-in, new battery, or the count started over
        startRestartDay(now, count)
        return
    }
    if (now - since < DAY_MS) return

    // A silent spell makes the period longer than a day: judge its average, as one day.
    long rise = count - base
    long perDay = Math.round(rise * (double) DAY_MS / (now - since))
    startRestartDay(now, count)
    state.restartsPerDay = perDay
    state.restartDaysHigh = perDay >= BATTERY_FAILING_RESTARTS_PER_DAY ? ((state.restartDaysHigh ?: 0) as int) + 1 : 0
    state.restartDaysFlat = rise == 0 ? ((state.restartDaysFlat ?: 0) as int) + 1 : 0
    logDebug("Battery health : ${perDay} restarts a day (days high ${state.restartDaysHigh}, days flat ${state.restartDaysFlat})")

    boolean failing = device.currentValue("batteryHealth") == "failing"
    if (!failing && state.restartDaysHigh >= BATTERY_HEALTH_DAYS) {
        String desc = "battery is failing: the sensor restarts about ${perDay} times a day (battery reads ${device.currentValue("battery")}%)"
        sendEvent(name: "batteryHealth", value: "failing", descriptionText: "${device.displayName} ${desc}")
        logWarn("Battery health : ${desc}")
    } else if (failing && state.restartDaysFlat >= BATTERY_HEALTH_DAYS) {
        setBatteryHealthOk("no restart for ${BATTERY_HEALTH_DAYS} days")
    }
}

private void startRestartDay(long now, long count) {
    state.restartsSince = now
    state.restartsBase = count
}

/** A new battery: start counting again at the next check-in. */
private void resetBatteryHealth() {
    ["restartsSince", "restartsBase", "restartsPerDay", "restartDaysHigh", "restartDaysFlat"].each { state.remove(it) }
    if (device.currentValue("batteryHealth") == "failing") setBatteryHealthOk("battery replaced")
}

private void setBatteryHealthOk(String reason) {
    sendEvent(name: "batteryHealth", value: "ok", descriptionText: "${device.displayName} battery is ok: ${reason}")
    logInfo("Battery health : ok, ${reason}")
}

// ─── Zigbee command primitives ─────────────────────────────────────────────

private void sendZigbeeCommands(List<String> cmds) {
    // sendHubCommand dispatches immediately, unlike returning a List from a
    // command handler (which the platform queues and flushes later).

    logTrace("sendZigbeeCommands received : ${cmds}")
    sendHubCommand(new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE))
}

// ─── Pure-computation utilities ────────────────────────────────────────────

@CompileStatic
private String reverseHexString(String hexString) {
    // Byte-swap a big/little-endian hex string (even-length, byte pairs).
    StringBuilder reversed = new StringBuilder(hexString.length())
    for (int i = hexString.length(); i > 0; i -= 2) {
        reversed.append(hexString.substring(i - 2, i))
    }
    return reversed.toString()
}

// Decode a ZCL Character String hex payload to ASCII text. Skips non-printable
// bytes — including the leading 1-byte length prefix that ZCL prepends to
// character strings — so the result is the readable content only.
@CompileStatic
private String hexToText(String hex) {
    if (!hex) return ""
    // Char-string attrs sometimes arrive already decoded (e.g. "lumi.weather")
    // and other times as length-prefixed hex — return the input untouched if
    // it isn't pure hex.
    if (!(hex ==~ /[0-9a-fA-F]+/)) return hex
    StringBuilder out = new StringBuilder()
    for (int i = 0; i + 1 < hex.length(); i += 2) {
        int c = Integer.parseInt(hex.substring(i, i + 2), 16)
        if (c >= 0x20 && c < 0x7F) out.append((char) c)
    }
    return out.toString()
}

// Type-aware integer parse for Xiaomi check-in TLV payloads.
// The dataPayload hex string has already been byte-reversed to big-endian.
// ZCL unsigned types (0x20–0x27): parse as unsigned.
// ZCL signed types   (0x28–0x2F): parse as signed (two's complement).
@CompileStatic
private long parseCheckinInt(String dataPayload, int dataType) {
    long raw = Long.parseLong(dataPayload, 16)
    // Signed types: 0x28 (INT8), 0x29 (INT16), 0x2A (INT24), 0x2B (INT32), ...
    if (dataType >= 0x28 && dataType <= 0x2F) {
        int bits = dataPayload.length() * 4
        if (raw >= (1L << (bits - 1))) {
            raw -= (1L << bits)
        }
    }
    return raw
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
