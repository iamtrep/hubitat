// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 * Fujitsu Mini-Split — Child Driver
 *
 * One device per Fujitsu indoor unit.
 *
 * Capability strategy: the standard Thermostat capability is constrained to the
 * canonical Hubitat enums (modes: off/heat/cool/auto[/emergency heat]; fan modes:
 * auto/circulate/on). setSupportedThermostatModes / setSupportedThermostatFanModes
 * narrow that canonical set — they cannot extend it. The Fujitsu-specific values
 * (dry / fan_only modes; quiet/low/medium/high fan speeds) live on a parallel
 * custom surface: fujitsuMode + fanSpeed attributes, setFujitsuMode + setFanSpeed
 * commands. Dashboards and Alexa/Google use the canonical Thermostat surface for
 * the 80% case; automations needing dry/fan_only or specific fan speeds use the
 * custom surface.
 *
 * Receives state via parent.updateState(Map); writes via
 * parent.sendCommand(dni, name, intValue).
 */

import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

metadata {
    definition(
        name: "Fujitsu Mini-Split",
        namespace: "iamtrep",
        author: "pj",
        importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/integrations/FGLair/FujitsuMiniSplit.groovy"
    ) {
        capability "Thermostat"
        capability "TemperatureMeasurement"
        capability "Refresh"
        capability "Sensor"
        capability "Actuator"

        attribute "supportedThermostatFanModes", "JSON_OBJECT"
        attribute "supportedThermostatModes",    "JSON_OBJECT"
        attribute "outdoorTemperature",          "number"
        attribute "fujitsuMode",                 "string"
        attribute "fanSpeed",                    "string"
        attribute "errorCode",                   "number"
        attribute "opStatus",                    "number"
        attribute "operationStatus",             "string"
        attribute "healthStatus",                "enum", ["online", "offline"]
        attribute "commandStatus",               "enum", ["ok", "failed"]
        attribute "minHeatingSetpoint",          "number"
        attribute "maxHeatingSetpoint",          "number"
        attribute "minCoolingSetpoint",          "number"
        attribute "maxCoolingSetpoint",          "number"
        attribute "unitTemperature",             "number"
        attribute "unitSetpoint",                "number"
        attribute "controlBias",                 "number"

        command "setFujitsuMode", [[name: "mode*", type: "ENUM",
                                    description: "Fujitsu operation mode",
                                    constraints: ["off","heat","cool","auto","dry","fan_only"]]]
        command "setFanSpeed",    [[name: "speed*", type: "ENUM",
                                    description: "Fujitsu fan speed",
                                    constraints: ["auto","quiet","low","medium","high"]]]
    }

    preferences {
        input name: "heatOffset", type: "enum", title: "Heating: unit sensor offset (°C)",
              description: "How much warmer the unit's sensor reads than the room in heat mode. Readings and setpoints are corrected by it, so the device works in room temperature.",
              options: OFFSET_OPTIONS, defaultValue: "0.0"
        input name: "coolOffset", type: "enum", title: "Cooling: unit sensor offset (°C)",
              description: "The same correction for cool and dry modes.",
              options: OFFSET_OPTIONS, defaultValue: "0.0"
        input name: "optimisticUpdates", type: "bool",
              title: "Optimistic attribute updates on write",
              description: "When on, attributes reflect the requested value immediately on command. When off, attributes only update on the next poll cycle (truthful cloud state).",
              defaultValue: true
        input name: "txtEnable",   type: "bool", title: "Enable info logging", defaultValue: true
        input name: "debugEnable", type: "bool", title: "Enable debug logging",           defaultValue: false, submitOnChange: true
        if (debugEnable) {
            input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
        }
    }
}

@Field static final String CODE_VERSION = "0.5.0"
// Under room control, temperature shows the room reading the parent sent if it is this recent.
@Field static final long ROOM_TEMP_MAX_AGE_MS = 900_000L
// A held low setpoint is dropped if the unit hasn't reported heat by then.
@Field static final long HELD_SETPOINT_MS = 600_000L
// A poll can land before a write reaches the cloud and still report the old value.
// For this long after a write, a polled value that disagrees with it is ignored.
@Field static final long WRITE_SETTLE_MS = 30_000L
// Writes awaiting the poll that confirms them, per device: property -> [value, at]. Commands,
// the parent's poll and write results touch it at the same time, and a driver's state is written
// back whole, so it lives here and changes only through atomic map methods. A reboot or push
// loses it, which is harmless once WRITE_SETTLE_MS has passed.
@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, Map>> RECENT_WRITES = new ConcurrentHashMap<>()
// The newest cloud update time seen per device and polled property (data_updated_at, keyed as in
// updateState's map). A newer time is a report from the unit; the same time is a repeat. Empty
// after a reboot or push, so the first poll after one sends every value.
@Field static final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> LAST_REPORT = new ConcurrentHashMap<>()
@Field static final int DEBUG_LOG_TIMEOUT = 1800

@Field static final List<String> SUPPORTED_STD_MODES = ["\"off\"", "\"heat\"", "\"cool\"", "\"auto\""]
@Field static final List<String> SUPPORTED_STD_FAN_MODES = ["\"auto\"", "\"on\""]
// Setpoint range in °C, per role.
@Field static final Map<String, BigDecimal> SETPOINT_MIN_C = ["heat": 16, "cool": 18]
@Field static final BigDecimal SETPOINT_MAX_C = 30
// Sensor offsets in 0.5 °C steps, the unit's setpoint grid, so a corrected setpoint stays writable.
@Field static final List<Map> OFFSET_OPTIONS = (-8..8).collect { int i ->
    String v = (i / 2).toBigDecimal().setScale(1).toPlainString()
    [(v): i == 0 ? "0.0 (no correction)" : (i > 0 ? "+${v}" : v)]
}

void installed() { logDebug "installed"; state.version = CODE_VERSION; initialize() }
void updated() {
    logDebug "updated"
    unschedule()
    // unschedule() also cancels a pending pushHeldSetpoint; re-arm it rather than wait for the next poll.
    if (state.heldSetpoint) sendHeldSetpoint()
    initialize()
    applyOffsetChange()
    if (settings.debugEnable || settings.traceEnable) runIn(DEBUG_LOG_TIMEOUT, "logsOff")
}
// Re-seeds the supported-mode lists and setpoint bounds, which a driver swap leaves unset.
// A swap clears state, so the room-control bias is asked back from the parent.
void deviceTypeUpdated() {
    logDebug "driver change detected"
    initialize()
    if (state.controlBias == null) {
        Object bias = parent?.controlBiasFor(device.deviceNetworkId)
        if (bias != null) setControlBias(bias as BigDecimal)
    }
}
void initialize() {
    logDebug "initialize"
    if (state.version != CODE_VERSION) {
        logVer "new version: ${CODE_VERSION} (was: ${state.version})"
        state.version = CODE_VERSION
        state.remove("recentWrites")
    }
    sendEvent(name: "supportedThermostatModes",    value: SUPPORTED_STD_MODES)
    sendEvent(name: "supportedThermostatFanModes", value: SUPPORTED_STD_FAN_MODES)
    emitBounds()
}

void refresh() {
    logDebug "refresh"
    parent?.refreshUnit(device.deviceNetworkId)
}

// Bounds are the unit's range shifted into room terms by each role's offset.
private void emitBounds() {
    String scale = getTemperatureScale()
    sendEvent(name: 'minHeatingSetpoint', value: convertFromC(SETPOINT_MIN_C.heat - offsetC("heat")), unit: scale)
    sendEvent(name: 'maxHeatingSetpoint', value: convertFromC(SETPOINT_MAX_C - offsetC("heat")), unit: scale)
    sendEvent(name: 'minCoolingSetpoint', value: convertFromC(SETPOINT_MIN_C.cool - offsetC("cool")), unit: scale)
    sendEvent(name: 'maxCoolingSetpoint', value: convertFromC(SETPOINT_MAX_C - offsetC("cool")), unit: scale)
}

// --- Sensor offsets ---
// The unit regulates on its own sensor, which can read warmer or cooler than the room. With an
// offset, temperature and setpoints are in room terms: reading = unit - offset, unit setpoint =
// setpoint + offset. Heat uses heatOffset; cool and dry use coolOffset; auto, off and fan_only keep
// the last heat or cool role.

private BigDecimal offsetC(String role) {
    // Room control in the parent replaces the fixed heat offset with the bias it computes.
    BigDecimal c = role == "heat" && state.controlBias != null ? toDecimal(state.controlBias) : (toDecimal(settings["${role}Offset"]) ?: 0)
    return (c * 2).setScale(0, java.math.RoundingMode.HALF_UP) / 2
}

// --- Room control (from the parent) ---
// The parent runs the control loop on room sensors and hands over the heat bias in °C; it is used
// in place of heatOffset, so the setpoint resend and bounds follow it like a preference change.

void setControlBias(BigDecimal biasC) {
    state.controlBias = biasC
    sendEvent(name: "controlBias", value: biasC, unit: "°C",
              descriptionText: "${device} control bias is ${biasC}°C")
    emitBounds()
    applyOffsetChange()
}

void clearControlBias() {
    if (state.controlBias == null) return
    state.remove("controlBias")
    state.remove("roomTemp")
    logCfg "room control off: heat offset back to ${offsetC('heat')}°C"
    sendEvent(name: "controlBias", value: offsetC("heat"), unit: "°C",
              descriptionText: "${device} control bias is the fixed heat offset, ${offsetC('heat')}°C")
    emitBounds()
    applyOffsetChange()
}

// Room reading in the hub's scale; temperature shows it while room control is on.
void setRoomTemperature(BigDecimal t) {
    if (state.controlBias == null || t == null) return
    state.roomTemp = [value: t, at: now()]
    sendEvent(name: "temperature", value: t, unit: getTemperatureScale(),
              descriptionText: "${device} temperature is ${t}${getTemperatureScale()} (room sensors)")
}

private BigDecimal roomTemperature() {
    Map r = state.roomTemp as Map
    if (state.controlBias == null || r == null || now() - (r.at as long) > ROOM_TEMP_MAX_AGE_MS) return null
    return toDecimal(r.value)
}

private BigDecimal offsetInScale(String role) {
    BigDecimal c = offsetC(role)
    return getTemperatureScale() == 'F' ? c * 9 / 5 : c
}

private static String roleOf(String fujMode) {
    if (fujMode == "heat") return "heat"
    if (fujMode in ["cool", "dry"]) return "cool"
    return null
}

private String activeRole() {
    return roleOf(state.unitMode as String) ?: (state.lastRole as String) ?: "heat"
}

// A changed offset moves the unit's setpoint so the room setpoint stays where it was.
private void applyOffsetChange() {
    Map applied = [heat: offsetC("heat"), cool: offsetC("cool")]
    Map prev = (state.appliedOffsets as Map) ?: [heat: 0, cool: 0]
    state.appliedOffsets = applied
    String role = roleOf(state.unitMode as String)
    if (role == null || (prev[role] as BigDecimal) == applied[role]) return
    BigDecimal sp = device.currentValue("${role}ingSetpoint") as BigDecimal
    if (sp == null) return
    logCfg "${role} offset ${prev[role]} -> ${applied[role]}°C: resending ${role}ingSetpoint ${sp}${getTemperatureScale()}"
    pushSetpointToUnit(role, clampSetpoint(role, sp))
}

private BigDecimal convertFromC(BigDecimal celsius) {
    if (getTemperatureScale() == 'F') {
        return (celsius * 9 / 5 + 32).setScale(1, java.math.RoundingMode.HALF_UP)
    }
    return celsius.setScale(1, java.math.RoundingMode.HALF_UP)
}

// --- Write commands ---

@Field static final Map<String, Integer> OP_MODE_INV = [
    "off": 0, "auto": 2, "cool": 3, "dry": 4, "fan_only": 5, "heat": 6
]
@Field static final Map<String, Integer> FAN_MODE_INV = [
    "quiet": 0, "low": 1, "medium": 2, "high": 3, "auto": 4
]
@Field static final List<String> FUJITSU_ALL_MODES = ["off","heat","cool","auto","dry","fan_only"]
@Field static final List<String> FUJITSU_ALL_FAN_SPEEDS = ["auto","quiet","low","medium","high"]

void setThermostatMode(String mode) {
    if (!(mode in CANONICAL_MODES)) {
        logWarn "setThermostatMode(${mode}): not in canonical set — use setFujitsuMode for dry/fan_only"
        return
    }
    writeMode(mode)
}

void setFujitsuMode(String mode) {
    if (!(mode in FUJITSU_ALL_MODES)) {
        logWarn "setFujitsuMode(${mode}): not supported"
        return
    }
    writeMode(mode)
}

private void writeMode(String mode) {
    Integer code = OP_MODE_INV[mode]
    if (code == null) { logWarn "writeMode(${mode}): no int code"; return }
    if (mode != "heat") state.remove("heldSetpoint")
    String prevMode = device.currentValue("fujitsuMode")
    logCmd "setting operation_mode -> ${mode} (${code})"
    writeToUnit("operation_mode", code)

    // Auto-push the stored mode-specific setpoint when transitioning into heat or cool.
    BigDecimal preset = null
    if (mode == "heat" && prevMode != "heat") {
        preset = device.currentValue("heatingSetpoint") as BigDecimal
    } else if (mode == "cool" && prevMode != "cool") {
        preset = device.currentValue("coolingSetpoint") as BigDecimal
    }
    if (preset != null) {
        logInfo "mode change ${prevMode} -> ${mode}: stored ${mode}ingSetpoint is ${preset}${getTemperatureScale()}"
        pushSetpointToUnit(mode, preset)
    }

    if (!isOptimistic()) return
    BigDecimal sp = preset ?: (device.currentValue("thermostatSetpoint") as BigDecimal)
    emitMode(mode, device.currentValue("temperature") as BigDecimal, sp)
}

// report: operation_mode is a new report from the unit; opReport: so is any source of the
// operating state. Commands pass neither and send on change only.
private void emitMode(String fujMode, BigDecimal temp, BigDecimal sp, boolean report = false, boolean opReport = false) {
    sendPolled(report, [name: "fujitsuMode", value: fujMode,
              descriptionText: "${device} fujitsuMode is ${fujMode}"])
    String tMode = THERMOSTAT_MODE_FOR[fujMode]
    sendPolled(report, [name: "thermostatMode", value: tMode,
              descriptionText: "${device} mode is ${tMode}"])
    String opState = deriveOperatingState(fujMode, temp, sp,
                                          (state.defrostEstimate ?: device.currentValue("thermostatOperatingState")) as String)
    // No heat reaches the room during a defrost. The estimate is kept, so heating resumes after it
    // even when the room is within the band.
    if (state.defrosting && opState == "heating") {
        state.defrostEstimate = opState
        opState = "idle"
    } else if (state.defrostEstimate) {
        state.remove("defrostEstimate")
    }
    sendPolled(opReport, [name: "thermostatOperatingState", value: opState,
              descriptionText: "${device} operating state is ${opState}"])
}

private boolean isOptimistic() {
    return settings.optimisticUpdates == null ? true : (settings.optimisticUpdates as Boolean)
}

void setThermostatFanMode(String fanMode) {
    switch (fanMode) {
        case "auto":      writeFanSpeed("auto"); break
        case "on":        fanOn(); break
        case "circulate": fanCirculate(); break
        default: logWarn "setThermostatFanMode(${fanMode}): not supported — use setFanSpeed for quiet/low/medium/high"
    }
}

void setFanSpeed(String speed) {
    if (!(speed in FUJITSU_ALL_FAN_SPEEDS)) {
        logWarn "setFanSpeed(${speed}): not supported"
        return
    }
    writeFanSpeed(speed)
}

private void writeFanSpeed(String speed) {
    Integer code = FAN_MODE_INV[speed]
    if (code == null) { logWarn "writeFanSpeed(${speed}): no int code"; return }
    logCmd "setting fan_speed -> ${speed} (${code})"
    writeToUnit("fan_speed", code)
    if (!isOptimistic()) return
    emitFanSpeed(speed)
}

// Any fixed speed is a continuously running fan, which the canonical enum calls "on".
private void emitFanSpeed(String speed, boolean report = false) {
    sendPolled(report, [name: "fanSpeed", value: speed,
              descriptionText: "${device} fanSpeed is ${speed}"])
    String fanMode = speed == "auto" ? "auto" : "on"
    sendPolled(report, [name: "thermostatFanMode", value: fanMode,
              descriptionText: "${device} thermostatFanMode is ${fanMode}"])
}

// A value the unit reported goes out changed or not, so device.lastActivity moves; a repeat of
// what the cloud already held goes out only if it differs from the current value.
private void sendPolled(boolean report, Map evt) {
    if (!report) { sendChanged(evt); return }
    if (evt.value != null) sendEvent(evt)
}

// True when the poll carries a newer update time for this property than this device has seen.
// ISO-8601 UTC times in one format sort as text.
private boolean newReport(Map updatedAt, String key) {
    String t = updatedAt?.get(key)?.toString()
    if (!t) return false
    ConcurrentHashMap<String, String> seen = LAST_REPORT.computeIfAbsent(device.id.toString(), { String k -> new ConcurrentHashMap<String, String>() } as java.util.function.Function)
    String prev = seen.get(key)
    if (prev != null && t.compareTo(prev) <= 0) return false
    seen.put(key, t)
    return true
}

// Callers pass numbers or strings, depending on the app.
void setHeatingSetpoint(temp) { handleSetSetpoint("heat", temp) }
void setCoolingSetpoint(temp) { handleSetSetpoint("cool", temp) }

private void handleSetSetpoint(String role, def raw) {
    BigDecimal t = toDecimal(raw)
    if (t == null) { logWarn "set${role.capitalize()}Setpoint(${raw}): not a number — ignored"; return }
    BigDecimal clamped = clampSetpoint(role, t)
    String attrName = "${role}ingSetpoint"
    sendEvent(name: attrName, value: clamped, unit: getTemperatureScale(),
              descriptionText: "${device} ${attrName} is ${clamped}${getTemperatureScale()}")

    String mode = device.currentValue("fujitsuMode")
    boolean writeToUnit = (mode == role) || (mode in ["auto", "dry", "off", null])
    if (!writeToUnit) {
        logInfo "${attrName} stored as preset; unit currently in ${mode} mode, not pushing to unit"
        return
    }
    pushSetpointToUnit(role, clamped)
}

private BigDecimal toDecimal(def raw) {
    if (raw == null) return null
    try { return new BigDecimal(raw.toString().trim()) } catch (NumberFormatException e) { return null }
}

private BigDecimal clampSetpoint(String role, BigDecimal t) {
    BigDecimal lo = convertFromC(SETPOINT_MIN_C[role] - offsetC(role))
    BigDecimal hi = convertFromC(SETPOINT_MAX_C - offsetC(role))
    BigDecimal clamped = t
    if (clamped < lo) { logWarn "setpoint ${t} below min ${lo} — clamped"; clamped = lo }
    if (clamped > hi) { logWarn "setpoint ${t} above max ${hi} — clamped"; clamped = hi }
    return clamped
}

// clamped is in room terms; role picks the offset that turns it into the unit's setpoint.
private void pushSetpointToUnit(String role, BigDecimal clamped) {
    BigDecimal unitValue = clamped + offsetInScale(role)
    // Below the cool minimum a setpoint is valid only in heat. Written while the
    // unit is in any other mode, it is a value the unit can't honor, the kind that
    // jams the cloud write queue. Hold it until a poll confirms heat.
    if (unitValue < convertFromC(SETPOINT_MIN_C.cool) && state.unitMode != "heat") {
        state.heldSetpoint = [value: clamped, at: now()]
        logInfo "holding setpoint ${clamped}${getTemperatureScale()} until the unit reports heat mode"
        return
    }
    state.remove("heldSetpoint")
    BigDecimal aylaValue = scaleToAylaSetpoint(unitValue)
    String onUnit = unitValue != clamped ? ", unit ${unitValue}${getTemperatureScale()}" : ""
    logCmd "setting adjust_temperature -> ${clamped}${getTemperatureScale()} (raw ${aylaValue}${onUnit})"
    writeToUnit("adjust_temperature", aylaValue.toInteger())
    // thermostatSetpoint is the device-confirmed value — updated only by the next
    // poll, mirroring the built-in Ecobee integration model. heatingSetpoint /
    // coolingSetpoint are user-intent presets and update immediately at the call
    // site, regardless of the optimisticUpdates preference.
}

private ConcurrentHashMap<String, Map> recentWrites() {
    return RECENT_WRITES.computeIfAbsent(device.id.toString(), { String k -> new ConcurrentHashMap<String, Map>() } as java.util.function.Function)
}

private void writeToUnit(String property, Integer value) {
    recentWrites().put(property, [value: value, at: now()])
    parent?.sendCommand(device.deviceNetworkId, property, value)
}

// The polled value, or null while it still disagrees with a recent write.
private def settled(String property, Object polled) {
    Map w = recentWrites().get(property)
    if (w == null || polled == null) return polled
    if (now() - (w.at as long) < WRITE_SETTLE_MS && (polled as BigDecimal) != (w.value as BigDecimal)) {
        logRx "${property}: poll still reports ${polled}, ${w.value} was just written — ignored"
        return null
    }
    // Only this entry: a newer write that landed meanwhile stays pending.
    recentWrites().remove(property, w)
    return polled
}

void auto()           { setThermostatMode("auto") }
void cool()           { setThermostatMode("cool") }
void heat()           { setThermostatMode("heat") }
void off()            { setThermostatMode("off") }
void emergencyHeat()  { logWarn "emergencyHeat() not supported on Fujitsu mini-splits — routing to heat"; setThermostatMode("heat") }
void fanAuto()        { setThermostatFanMode("auto") }
void fanOn()          { logCmd "fanOn() routes to setFanSpeed(\"high\")"; setFanSpeed("high") }
void fanCirculate()   { logWarn "fanCirculate() not a standard Fujitsu fan setting — routing to setFanSpeed(\"low\")"; setFanSpeed("low") }

// --- Inbound state from parent ---

@Field static final Map<Integer, String> OP_MODE = [
    0: "off", 1: null, 2: "auto", 3: "cool", 4: "dry", 5: "fan_only", 6: "heat"
]
@Field static final Map<Integer, String> FAN_MODE = [
    0: "quiet", 1: "low", 2: "medium", 3: "high", 4: "auto"
]
// op_status values; anything else shows as "unknown <value>".
@Field static final int OP_STATUS_DEFROST = 16777216
@Field static final Map<Integer, String> OP_STATUS = [0: "normal", (16777216): "defrost"]
@Field static final List<String> CANONICAL_MODES = ["off", "heat", "cool", "auto"]
// thermostatMode only holds canonical values. Dry runs the compressor on its
// cooling cycle; fan_only runs no compressor at all.
@Field static final Map<String, String> THERMOSTAT_MODE_FOR = [
    "off": "off", "heat": "heat", "cool": "cool", "auto": "auto", "dry": "cool", "fan_only": "off"
]

void updateState(Map data) {
    logTrace "updateState(${data})"
    // A code push doesn't run updated(); the parent calls this every poll.
    if (state.version != CODE_VERSION) initialize()
    def opMode = settled("operation_mode", data.opMode)
    def adjustTemp = settled("adjust_temperature", data.adjustTemp)
    def fanSpeed = settled("fan_speed", data.fanSpeed)
    // Per property: a newer cloud update time is a report from the unit, sent changed or not;
    // otherwise the poll repeats what the cloud held and only a changed value goes out. A value
    // ignored by settled() leaves its time unseen.
    Map updatedAt = data.updatedAt as Map
    boolean modeRpt = opMode != null && newReport(updatedAt, "opMode")
    boolean spRpt = adjustTemp != null && newReport(updatedAt, "adjustTemp")
    boolean fanRpt = fanSpeed != null && newReport(updatedAt, "fanSpeed")
    boolean tempRpt = data.displayTemp != null && newReport(updatedAt, "displayTemp")
    String fujMode = opMode != null ? OP_MODE[(int) opMode] : null
    if (roleOf(fujMode)) state.lastRole = roleOf(fujMode)
    String role = roleOf(fujMode) ?: activeRole()
    BigDecimal off = offsetInScale(role)
    BigDecimal unitTemp = data.displayTemp != null ? aylaSensorToScale(data.displayTemp) : null
    BigDecimal temp = unitTemp != null ? (unitTemp - off).setScale(1, java.math.RoundingMode.HALF_UP) : null
    BigDecimal sp = adjustTemp != null ? (aylaSetpointToScale(adjustTemp) - off).setScale(1, java.math.RoundingMode.HALF_UP) : null
    // Temperature and setpoint go out before the mode and operating state, so a
    // subscriber to thermostatOperatingState reads the values it was derived from.
    if (unitTemp != null) {
        sendPolled(tempRpt, [name: "unitTemperature", value: unitTemp, unit: getTemperatureScale(),
                  descriptionText: "${device} unit sensor is ${unitTemp}${getTemperatureScale()}"])
    }
    if (adjustTemp != null) {
        BigDecimal unitSp = aylaSetpointToScale(adjustTemp)
        sendPolled(spRpt, [name: "unitSetpoint", value: unitSp, unit: getTemperatureScale(),
                  descriptionText: "${device} unit setpoint is ${unitSp}${getTemperatureScale()}"])
    }
    BigDecimal room = roomTemperature()
    if (room != null) {
        sendChanged(name: "temperature", value: room, unit: getTemperatureScale(),
                  descriptionText: "${device} temperature is ${room}${getTemperatureScale()} (room sensors)")
    } else if (temp != null) {
        String onUnit = off != 0 ? " (unit sensor ${unitTemp}${getTemperatureScale()})" : ""
        sendPolled(tempRpt, [name: "temperature", value: temp, unit: getTemperatureScale(),
                  descriptionText: "${device} temperature is ${temp}${getTemperatureScale()}${onUnit}"])
    }
    if (sp != null) {
        sendPolled(spRpt, [name: "thermostatSetpoint", value: sp, unit: getTemperatureScale(),
                  descriptionText: "${device} thermostatSetpoint is ${sp}${getTemperatureScale()}"])
        // Mirror to mode-specific slot. Bootstrap empty heat/cool attributes on first observation.
        String modeNow = fujMode ?: device.currentValue("fujitsuMode")
        // A held setpoint is the user's newer intent; don't overwrite it with the unit's old value.
        boolean holding = state.heldSetpoint != null
        if ((modeNow == "heat" && !holding) || device.currentValue("heatingSetpoint") == null) {
            sendPolled(spRpt, [name: "heatingSetpoint", value: sp, unit: getTemperatureScale(),
                      descriptionText: "${device} heatingSetpoint is ${sp}${getTemperatureScale()}"])
        }
        if (modeNow == "cool" || device.currentValue("coolingSetpoint") == null) {
            sendPolled(spRpt, [name: "coolingSetpoint", value: sp, unit: getTemperatureScale(),
                      descriptionText: "${device} coolingSetpoint is ${sp}${getTemperatureScale()}"])
        }
    }
    // Before the mode, whose operating state depends on it.
    if (data.opStatus != null) {
        Integer prev = device.currentValue("opStatus") as Integer
        Integer st = data.opStatus as Integer
        String text = OP_STATUS[st] ?: "unknown ${st}".toString()
        boolean opStatusRpt = newReport(updatedAt, "opStatus")
        state.defrosting = st == OP_STATUS_DEFROST
        sendPolled(opStatusRpt, [name: "opStatus", value: st,
                  descriptionText: "${device} opStatus is ${st}"])
        sendPolled(opStatusRpt, [name: "operationStatus", value: text,
                  descriptionText: "${device} operation status is ${text}"])
        if (prev != null && prev != st) logInfo "operation status: ${text} (opStatus ${prev} -> ${st})"
    }
    if (fujMode != null) {
        state.unitMode = fujMode  // poll-confirmed, unlike the optimistic fujitsuMode attribute
        emitMode(fujMode, temp != null ? temp : device.currentValue("temperature") as BigDecimal,
                 sp != null ? sp : device.currentValue("thermostatSetpoint") as BigDecimal,
                 modeRpt, modeRpt || tempRpt || spRpt)
    }
    sendHeldSetpoint()
    if (fanSpeed != null) {
        String speed = FAN_MODE[(int) fanSpeed]
        if (speed != null) emitFanSpeed(speed, fanRpt)
    }
    // A unit without an outdoor sensor reports 0, which is also a real -17.8 °C (0 °F) on one that has it.
    boolean noOutdoor = data.outdoorTemp != null && (data.outdoorTemp as BigDecimal) == 0 && device.currentValue("outdoorTemperature") == null
    if (data.outdoorTemp != null && !noOutdoor) {
        BigDecimal ot = aylaSensorToScale(data.outdoorTemp)
        sendPolled(newReport(updatedAt, "outdoorTemp"), [name: "outdoorTemperature", value: ot, unit: getTemperatureScale(),
                  descriptionText: "${device} outdoor temperature is ${ot}${getTemperatureScale()}"])
    }
    if (data.errorCode != null) {
        Integer prev = device.currentValue("errorCode") as Integer
        Integer code = data.errorCode as Integer
        sendPolled(newReport(updatedAt, "errorCode"), [name: "errorCode", value: code,
                  descriptionText: "${device} errorCode is ${code}"])
        if (prev != null && prev == 0 && code != 0) {
            logWarn "errorCode set to ${code}"
        } else if (prev != null && prev != 0 && code == 0) {
            logInfo "errorCode cleared (was ${prev})"
        }
    }
    // Device metadata — visible on the device edit page's Data section.
    [modelName: "modelName", firmwareVersion: "firmwareVersion",
     deviceName: "deviceName", commVersion: "commVersion"].each { String key, String dataKey ->
        def v = data[key]
        if (v != null && v.toString() != "" && device.getDataValue(dataKey) != v.toString()) {
            device.updateDataValue(dataKey, v.toString())
        }
    }
}

private void sendHeldSetpoint() {
    Map held = state.heldSetpoint as Map
    if (!held) return
    if (now() - (held.at as long) > HELD_SETPOINT_MS) {
        state.remove("heldSetpoint")
        logInfo "held setpoint ${held.value} not sent: the unit didn't report heat mode"
        return
    }
    // From its own handler: this runs inside the manager's poll callback, and
    // calling back into the manager from there may wait on its singleThreaded lock.
    if (state.unitMode == "heat") runIn(1, "pushHeldSetpoint")
}

void pushHeldSetpoint() {
    Map held = state.heldSetpoint as Map
    if (held && state.unitMode == "heat") pushSetpointToUnit("heat", held.value as BigDecimal)
}

// Called by the parent with the service's own evidence: offline while the service is
// unreachable or reports the device offline. The reason goes in the event description.
void updateHealth(String status, String reason = null) {
    String prev = device.currentValue("healthStatus")
    String why = reason ? ": ${reason}" : ""
    if (!sendChanged(name: "healthStatus", value: status, descriptionText: "${device.displayName} is ${status}${why}")) return
    if (prev == null) return
    if (status == "offline") logWarn "offline${why}"
    else logInfo "back online"
}

// Returns true when the event was sent. Values compare as text, the way the hub stores them.
// An attribute the metadata does not declare has no current value and is sent every time.
boolean sendChanged(Map evt) {
    if (evt.value == null) return false
    if (device.currentState(evt.name as String)?.value == evt.value.toString()) return false
    sendEvent(evt)
    return true
}

// Called by the parent with the outcome of each property write. A failed write
// is not retried; the next poll restores the attributes to the unit's real state.
void commandResult(String property, boolean ok) {
    if (!ok) {
        // The next poll reports the unit's real value.
        recentWrites().remove(property)
    }
    String status = ok ? "ok" : "failed"
    sendEvent(name: "commandStatus", value: status,
              descriptionText: "${device} ${property} write ${status}")
    if (!ok) logWarn "${property} write failed"
}

// The cloud doesn't report whether the compressor is running (op_status tells only defrost from normal),
// so this is a thermostat-style estimate: start heating once the room is a band
// below the setpoint, keep heating until it reaches the setpoint; cooling mirrors it.
private String deriveOperatingState(String mode, BigDecimal temp, BigDecimal sp, String prev) {
    if (mode == "fan_only") return "fan only"
    if (!(mode in ["heat", "cool", "auto"]) || temp == null || sp == null) return "idle"
    BigDecimal band = getTemperatureScale() == 'F' ? 0.9 : 0.5
    if (mode != "cool") {
        if (temp <= sp - band) return "heating"
        if (prev == "heating" && temp < sp) return "heating"
    }
    if (mode != "heat") {
        if (temp >= sp + band) return "cooling"
        if (prev == "cooling" && temp > sp) return "cooling"
    }
    return "idle"
}

// Sensor readings (display_temperature, outdoor_temperature) are in hundredths
// of °F on this unit. Empirically verified 2026-05-18 against ambient
// readings: raw 7000 = 70.0°F = 21.1°C (indoor display), raw 5500 = 55.0°F =
// 12.8°C (outdoor, matched ambient). Independent of the hub's temperature
// scale; we always convert to it.
//
// Note: ayla-iot-unofficial (the HA dependency) uses a linear range-map
// formula instead — raw [4000, 9500] -> [-10, +45]°C. Applying that to this
// unit produces values ~8°C off on outdoor. The Python lib's constants are
// presumably for a different model/firmware variant. If a future unit
// reports values outside the [3200, 11200] hundredths-of-°F range (-18°C to
// +49°C, well past mini-split sensor limits), the lib formula may need to
// be re-considered with a per-unit override.
private BigDecimal aylaSensorToScale(def raw) {
    BigDecimal fahrenheit = (raw as BigDecimal) / 100
    if (getTemperatureScale() == 'C') {
        BigDecimal celsius = (fahrenheit - 32) * 5 / 9
        return celsius.setScale(1, java.math.RoundingMode.HALF_UP)
    }
    return fahrenheit.setScale(1, java.math.RoundingMode.HALF_UP)
}

// Setpoint (adjust_temperature): tenths of °C, regardless of the unit's
// display scale. Empirically verified 2026-05-18: raw 180 = 18.0°C.
private BigDecimal aylaSetpointToScale(def raw) {
    BigDecimal celsius = (raw as BigDecimal) / 10
    if (getTemperatureScale() == 'F') {
        return (celsius * 9 / 5 + 32).setScale(1, java.math.RoundingMode.HALF_UP)
    }
    return celsius.setScale(1, java.math.RoundingMode.HALF_UP)
}

// Fujitsu units accept setpoints only in 0.5°C increments. Writing a finer
// value (e.g. 228 = 22.8°C from a 73°F hub setting) causes the Ayla cloud to
// queue the datapoint as pending-to-unit indefinitely, blocking every later
// setpoint write — including from the FGLair app — until the unit's account
// binding is reset or the queue drains (a few minutes after writes stop).
// Snap to the nearest 0.5°C before scaling to tenths.
private BigDecimal scaleToAylaSetpoint(BigDecimal scaleValue) {
    BigDecimal celsius = scaleValue
    if (getTemperatureScale() == 'F') {
        celsius = (scaleValue - 32) * 5 / 9
    }
    return (celsius * 2).setScale(0, java.math.RoundingMode.HALF_UP) * 5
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
