// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT

/*
 Humidity-Based Fan Controller

 Controls a bathroom extractor fan based on humidity levels compared to a reference sensor.
 Multiple sensors per role are supported; the median reading is used.

 == Architecture ==

 Two subsystems:

 1. HUMIDITY STATE MACHINE (tracks sensor readings with debounced transitions)

    States: NORMAL, PENDING_HIGH, HIGH, PENDING_NORMAL

    Activation threshold:
      bathroom >= absoluteLow + tolerance
      AND (bathroom > reference + highOffset
           OR bathroom > absoluteHigh
           OR fast-climb)

    Activation-delay bypasses (NORMAL → HIGH or PENDING_HIGH → HIGH
    directly, all evaluated AFTER the snapshot is captured):
      - fast-climb (rate-based, multi-event):
          >= burstEventCount events within burstWindowSeconds AND
          slope across the last burstEventCount samples (within
          slopeWindowSeconds) >= slopeActivationThreshold %RH/min
      - excessive-change (delta-based, single-event):
          current bathroom sample - previous sample >= excessiveChangeThreshold
          (samples are the %RH median in both comparison modes)
          Complements fast-climb for slow sensors that report one big
          jump rather than a burst. Disabled by default (threshold = 0).
      - absolute-high (mid-pending only): bathroom > absoluteHigh while
          already in PENDING_HIGH.

    Occupancy gate (optional): when occupancySensors is configured, the
    fast-climb bypass requires motion to be currently active OR to have
    been active within occupancyWindowSeconds. With no sensors configured
    the gate is dormant.

    Deactivation threshold:
      bathroom < absoluteLow - tolerance
      OR bathroom < max(snapshot, liveReference) + normalOffset
      (snapshot = reference humidity captured at activation time; the live
       reference takes over as the floor if it rises above the snapshot
       mid-cycle, since the bathroom cannot dry below outside humidity)

                  above activation                    activation delay
                    threshold                           expires
    NORMAL ─────────────────────────> PENDING_HIGH ──────────────────> HIGH
      ▲                                    │                            │
      │          drops below               │                            │
      │       activation threshold         │                            │
      └────────────────────────────────────┘                            │
      │                                                                 │
      │           deactivation delay                below deactivation  │
      │               expires                           threshold       │
      └──────────────────────────── PENDING_NORMAL <────────────────────┘
                                         │      ▲
                                         │      │ rises above
                                         │      │ deactivation threshold
                                         └──────┘

    Additional forced transition:
    - Max fan run timer expiry → any active state resets to NORMAL

 2. FAN CONTROL (reacts to events, not a state machine)

    Inputs:
    - Humidity state transitions (HIGH → turn on, NORMAL → turn off if app controls fan)
    - Restriction changes (restricted → turn off if we turned it on, unrestricted → turn on if HIGH);
      smoke and CO detectors count as restrictions, and their off skips the physical-run floor
    - External fan manipulation: a physical off is honored (clear our flag); a digital
      off while humidity is HIGH and not restricted turns the fan back on, at most
      once per 5 minutes (another app releasing a shared fan)
    - Switch verification results (failed → notify, succeeded → confirm control flag)
    - Max fan run timer expiry (no bathroom humidity event in maxFanRunTime → turn off and notify)

    State:
    - fanTurnedOnByApp: Boolean - did we turn the fan on? (set on command, cleared if verification fails)
    - pendingCommand: "on" / "off" / null - unverified command in flight
    - lastHumidityEventTime: Long - timestamp of last bathroom humidity event (resets max run timer)
    - maxFanRunSince: Long - start of the current max fan run window (null when not armed)

 3. HIGH HUMIDITY SWITCH (optional virtual switch synced to humidity state)

    Turned ON when humidity state is HIGH or PENDING_NORMAL.
    Turned OFF when humidity state is NORMAL or PENDING_HIGH.
 */
import groovy.transform.CompileStatic
import groovy.transform.Field
import com.hubitat.app.DeviceWrapper

@Field static final String APP_NAME = "Humidity-Based Fan Controller"
@Field static final String CODE_VERSION = "0.11.3"

// Humidity state machine states
@Field static final String HUMIDITY_NORMAL = "NORMAL"
@Field static final String HUMIDITY_PENDING_HIGH = "PENDING_HIGH"
@Field static final String HUMIDITY_HIGH = "HIGH"
@Field static final String HUMIDITY_PENDING_NORMAL = "PENDING_NORMAL"

// Default values
@Field static final Integer DEFAULT_HIGH_HUMIDITY_OFFSET = 20
@Field static final Integer DEFAULT_NORMAL_HUMIDITY_OFFSET = 15
@Field static final Integer DEFAULT_ABSOLUTE_HIGH_THRESHOLD = 90
@Field static final Integer DEFAULT_ABSOLUTE_LOW_THRESHOLD = 60
@Field static final Integer DEFAULT_ABSOLUTE_LOW_TOLERANCE = 2
@Field static final Integer DEFAULT_ACTIVATION_DELAY_SECONDS = 60
@Field static final Integer DEFAULT_DEACTIVATION_DELAY_SECONDS = 120
@Field static final Integer DEFAULT_SWITCH_VERIFICATION_TIMEOUT_SECONDS = 30
@Field static final Integer DEFAULT_SENSOR_INACTIVITY_TIMEOUT_MINUTES = 65
@Field static final Integer DEFAULT_REFERENCE_INACTIVITY_TIMEOUT_MINUTES = 360
@Field static final String ROLE_BATHROOM = "bathroom"
@Field static final String ROLE_REFERENCE = "reference"
@Field static final Integer DEFAULT_MAX_FAN_RUN_TIME_MINUTES = 120
@Field static final Integer DEFAULT_PHYSICAL_RUN_TIMER_MINUTES = 30
@Field static final BigDecimal DEFAULT_SLOPE_ACTIVATION_THRESHOLD = 2.5G
@Field static final Integer DEFAULT_BURST_EVENT_COUNT = 3
@Field static final Integer DEFAULT_BURST_WINDOW_SECONDS = 60
@Field static final Integer DEFAULT_SLOPE_WINDOW_SECONDS = 180
@Field static final BigDecimal DEFAULT_EXCESSIVE_CHANGE_THRESHOLD = 0G
@Field static final Integer SAMPLE_BUFFER_CAP = 20
@Field static final long REASSERT_GAP_MS = 300000L  // at most one re-assertion per 5 minutes
@Field static final Integer SAFETY_OFF_RESEND_SECONDS = 300  // fan-off resend interval while smoke or CO lasts
@Field static final Integer DEFAULT_OCCUPANCY_WINDOW_SECONDS = 600

// Dew-point mode (opt-in): thresholds/offsets are °C; replaces the %RH set when enabled.
@Field static final BigDecimal DEFAULT_DEWPOINT_HIGH_OFFSET = 4.0G
@Field static final BigDecimal DEFAULT_DEWPOINT_NORMAL_OFFSET = 3.0G
@Field static final BigDecimal DEFAULT_DEWPOINT_ABSOLUTE_HIGH = 22.0G
@Field static final BigDecimal DEFAULT_DEWPOINT_ABSOLUTE_LOW = 12.0G
@Field static final BigDecimal DEFAULT_DEWPOINT_LOW_TOLERANCE = 0.5G

definition(
    name: APP_NAME,
    namespace: "iamtrep",
    author: "pj",
    description: "Controls a bathroom extractor fan based on humidity levels compared to a reference sensor",
    menu: "Automations", // new in platform 2.5.0
    category: "Convenience",
    singleInstance: false,
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/HumidityFanController.groovy",
    iconUrl: "",
    iconX2Url: "",
    iconX3Url: ""
)

preferences {
    page(name: "mainPage")
}

Map mainPage() {
    dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
        section("Current Status") {
            paragraph getStatusText()
        }

        section("App Label") {
            label title: "Name this instance", required: false
        }

        section("Devices") {
            input "fanSwitch", "capability.switch", title: "Fan Switch", required: true
            input "bathroomHumiditySensors", "capability.relativeHumidityMeasurement", title: "Bathroom Humidity Sensor(s)", description: "Select one or more sensors - median value will be used", multiple: true, required: true
            input "referenceHumiditySensors", "capability.relativeHumidityMeasurement", title: "Reference Humidity Sensor(s)", description: "Select one or more sensors - median value will be used", multiple: true, required: true
            input "highHumiditySwitch", "capability.switch", title: "High Humidity State Switch (optional)", description: "Virtual switch to reflect high humidity state - ON when humidity is elevated", required: false
            input "notificationDevice", "capability.notification", title: "Notification Device (optional)", required: false
        }

        section("Thresholds", hideable: true, hidden: true) {
            input "highHumidityOffset", "number", title: "High Humidity Threshold Offset", description: "Turn ON when bathroom > reference + this value", defaultValue: DEFAULT_HIGH_HUMIDITY_OFFSET, required: true
            input "normalHumidityOffset", "number", title: "Normal Humidity Threshold Offset", description: "Turn OFF when bathroom < reference + this value", defaultValue: DEFAULT_NORMAL_HUMIDITY_OFFSET, required: true
            input "absoluteHighThreshold", "number", title: "Absolute High Threshold", description: "Turn ON if humidity exceeds this regardless of reference", defaultValue: DEFAULT_ABSOLUTE_HIGH_THRESHOLD, required: true
            input "absoluteLowThreshold", "number", title: "Absolute Low Threshold", description: "Center of the absolute low threshold band", defaultValue: DEFAULT_ABSOLUTE_LOW_THRESHOLD, required: true
            input "absoluteLowTolerance", "number", title: "Absolute Low Tolerance", description: "Tolerance band around absolute low (activation blocked below threshold+tolerance, deactivation triggered below threshold-tolerance)", defaultValue: DEFAULT_ABSOLUTE_LOW_TOLERANCE, required: true
        }

        section("Dew-Point Comparison (experimental)", hideable: true, hidden: true) {
            paragraph "Compare absolute moisture (dew point) instead of relative humidity. Removes temperature-driven RH gaps between rooms and avoids spurious deactivation as the bathroom warms during a shower. Requires that bathroom and reference sensors also report temperature; sensors missing temperature are skipped from the median."
            input "useDewPoint", "bool", title: "Use dew-point comparison", defaultValue: false, submitOnChange: true
            if (useDewPoint) {
                input "dewPointHighOffset", "decimal", title: "High Dew-Point Offset (°C)", description: "Turn ON when bathroom dew point > reference + this value", defaultValue: DEFAULT_DEWPOINT_HIGH_OFFSET, required: true
                input "dewPointNormalOffset", "decimal", title: "Normal Dew-Point Offset (°C)", description: "Turn OFF when bathroom dew point < snapshot + this value", defaultValue: DEFAULT_DEWPOINT_NORMAL_OFFSET, required: true
                input "dewPointAbsoluteHigh", "decimal", title: "Absolute High Dew Point (°C)", description: "Turn ON if dew point exceeds this regardless of reference", defaultValue: DEFAULT_DEWPOINT_ABSOLUTE_HIGH, required: true
                input "dewPointAbsoluteLow", "decimal", title: "Absolute Low Dew Point (°C)", description: "Center of the absolute low dew-point band", defaultValue: DEFAULT_DEWPOINT_ABSOLUTE_LOW, required: true
                input "dewPointLowTolerance", "decimal", title: "Absolute Low Tolerance (°C)", description: "Tolerance band around absolute low dew point", defaultValue: DEFAULT_DEWPOINT_LOW_TOLERANCE, required: true
            }
        }

        section("Single-Event Bypass", hideable: true, hidden: true) {
            paragraph "Bypass the activation delay when a single bathroom humidity reading jumps by at least this much from the previous reading. Complements fast-climb (which needs ≥3 events) for slow-reporting sensors. Set to 0 to disable."
            input "excessiveChangeThreshold", "decimal", title: "Excessive Change Threshold (%RH)", description: "Single-event Δ that bypasses activation delay; 0 disables", defaultValue: DEFAULT_EXCESSIVE_CHANGE_THRESHOLD, required: true
        }

        section("Fast-Climb Detection", hideable: true, hidden: true) {
            paragraph "Rate-based activation: trigger HIGH (skipping activation delay) when the bathroom sensor reports a burst of rising humidity events. Both conditions must hold."
            input "slopeActivationThreshold", "decimal", title: "Minimum Slope (%RH/min)", description: "Set to 0 to disable rate-based activation", defaultValue: DEFAULT_SLOPE_ACTIVATION_THRESHOLD, required: true
            input "burstEventCount", "number", title: "Burst Event Count", description: "Minimum bathroom events in the burst window", defaultValue: DEFAULT_BURST_EVENT_COUNT, required: true
            input "burstWindowSeconds", "number", title: "Burst Window (seconds)", description: "Lookback window for the burst count", defaultValue: DEFAULT_BURST_WINDOW_SECONDS, required: true
            input "slopeWindowSeconds", "number", title: "Slope Window (seconds)", description: "Lookback window for the slope computation", defaultValue: DEFAULT_SLOPE_WINDOW_SECONDS, required: true
        }

        section("Occupancy Gating (optional)", hideable: true, hidden: true) {
            paragraph "Restrict the fast-climb bypass to periods when motion has been detected, suppressing FPs from cooking steam or HVAC humidity drift. Leave the sensor list empty to disable the gate (fast-climb fires unconditionally)."
            input "occupancySensors", "capability.motionSensor", title: "Occupancy Motion Sensors", multiple: true, required: false
            input "occupancyWindowSeconds", "number", title: "Occupancy Window (seconds)", description: "Bypass remains armed for this long after the last motion-active event", defaultValue: DEFAULT_OCCUPANCY_WINDOW_SECONDS, required: true
        }

        section("Timing", hideable: true, hidden: true) {
            input "activationDelay", "number", title: "Activation Delay (seconds)", description: "How long humidity must stay high before activating", defaultValue: DEFAULT_ACTIVATION_DELAY_SECONDS, required: true
            input "deactivationDelay", "number", title: "Deactivation Delay (seconds)", description: "How long humidity must stay normal before deactivating", defaultValue: DEFAULT_DEACTIVATION_DELAY_SECONDS, required: true
            input "switchVerificationTimeout", "number", title: "Switch Verification Timeout (seconds)", description: "Timeout for verifying switch state change", defaultValue: DEFAULT_SWITCH_VERIFICATION_TIMEOUT_SECONDS, required: true
            input "sensorInactivityTimeout", "number", title: "Bathroom Sensor Inactivity Timeout (minutes)", description: "Leave out a bathroom sensor whose humidity has not reported in this time; its temperature or battery reports don't count. Longer than the sensor's slowest humidity report", defaultValue: DEFAULT_SENSOR_INACTIVITY_TIMEOUT_MINUTES, required: true
            input "referenceInactivityTimeout", "number", title: "Reference Sensor Inactivity Timeout (minutes)", description: "The same for reference sensors, which may report rarely in a steady room", defaultValue: DEFAULT_REFERENCE_INACTIVITY_TIMEOUT_MINUTES, required: true
            input "maxFanRunTime", "number", title: "Maximum Fan Run Time (minutes)", description: "Turn off fan after this time if no humidity events received (0 to disable)", defaultValue: DEFAULT_MAX_FAN_RUN_TIME_MINUTES, required: true
        }

        section("Manual Activation", hideable: true, hidden: true) {
            paragraph "When the fan turns on without a hub command (a wall switch press, or the device on its own), schedule an automatic off after this many minutes. The timer acts as a <b>minimum run floor</b>: humidity-driven and restriction-driven off requests are deferred until the floor elapses. An off at the wall switch still cancels it immediately. The hub-side Max Fan Run Time still applies as the upper bound."
            input "physicalRunTimerEnabled", "bool", title: "Auto-off after physical activation", defaultValue: false, submitOnChange: true
            if (physicalRunTimerEnabled) {
                input "physicalRunTimerMinutes", "number", title: "Run time after physical activation (minutes)", defaultValue: DEFAULT_PHYSICAL_RUN_TIMER_MINUTES, range: "1..240", required: true
            }
        }

        section("Restrictions", hideable: true, hidden: true) {
            input "restrictionSwitchesMustBeOff", "capability.switch", title: "Restriction Switches (Must Be OFF)", description: "Fan automation paused if ANY of these is ON", multiple: true, required: false
            input "restrictionSwitchesMustBeOn", "capability.switch", title: "Restriction Switches (Must Be ON)", description: "Fan automation paused if ANY of these is OFF", multiple: true, required: false
            input "smokeDetectors", "capability.smokeDetector", title: "Smoke Detectors", description: "Fan automation paused while ANY detects smoke; a fan the app turned on is turned off at once", multiple: true, required: false
            input "coDetectors", "capability.carbonMonoxideDetector", title: "CO Detectors", description: "The same, while ANY detects CO", multiple: true, required: false
        }

        section("Logging", hideable: true, hidden: true) {
            input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (debugEnable) {
                input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
            }
        }

        section("") {
            paragraph "<small>${APP_NAME} v${CODE_VERSION}</small>"
        }
    }
}

void installed() {
    logDebug("Installed with settings: ${settings}")
    initialize()
}

void updated() {
    logDebug("Updated with settings: ${settings}")
    unsubscribe()
    unschedule()
    initialize()
}

void initialize() {
    checkVersion(false)
    logDebug("Initializing...")

    // Migrate legacy `enableDebug` pref to the standard `debugEnable` name
    if (settings.enableDebug != null) {
        app.updateSetting("debugEnable", [value: settings.enableDebug as String, type: "bool"])
        app.removeSetting("enableDebug")
    }

    if (debugEnable || traceEnable) runIn(1800, "logsOff")

    // Initialize humidity state machine (only if not already set)
    if (state.humidityState == null) {
        state.humidityState = HUMIDITY_NORMAL
    }

    // Initialize fan control state (only if not already set)
    if (state.fanTurnedOnByApp == null) {
        state.fanTurnedOnByApp = false
    }

    // Clear stale pending command (verification timers were killed by unschedule())
    state.pendingCommand = null

    // Re-derive the physical-run floor from its start time (its timer was killed by unschedule())
    servicePhysicalRunFloor()

    // Sync high humidity switch with current state
    syncHighHumiditySwitch()

    // Subscribe to humidity changes from all sensors
    subscribe(bathroomHumiditySensors, "humidity", bathroomHumidityHandler)
    subscribe(referenceHumiditySensors, "humidity", referenceHumidityHandler)
    // Every humidity report, repeats included, so a sensor is judged live by its humidity, not by
    // its temperature or battery reports. A repeat of the current value leaves the state's date as is.
    subscribe(bathroomHumiditySensors, "humidity", "humidityReportHandler", [filterEvents: false])
    subscribe(referenceHumiditySensors, "humidity", "humidityReportHandler", [filterEvents: false])
    pruneHumidityReportTimes()

    // Subscribe to fan switch changes (for external manipulation detection)
    subscribe(fanSwitch, "switch", fanSwitchHandler)

    // Subscribe to restriction switches
    if (restrictionSwitchesMustBeOff) {
        subscribe(restrictionSwitchesMustBeOff, "switch", restrictionSwitchHandler)
    }
    if (restrictionSwitchesMustBeOn) {
        subscribe(restrictionSwitchesMustBeOn, "switch", restrictionSwitchHandler)
    }
    if (smokeDetectors) subscribe(smokeDetectors, "smoke", restrictionSwitchHandler)
    if (coDetectors) subscribe(coDetectors, "carbonMonoxide", restrictionSwitchHandler)

    // Subscribe to occupancy motion (gates the fast-climb bypass)
    if (occupancySensors) {
        subscribe(occupancySensors, "motion.active", occupancyHandler)
    }

    subscribe(location, "systemStart", "systemStartHandler")

    // Service any pending-state transition (timers were cleared by unschedule())
    servicePendingTransition()

    // Consistency check: if in HIGH/PENDING_NORMAL but snapshot is missing, reset to NORMAL
    if ((state.humidityState == HUMIDITY_HIGH || state.humidityState == HUMIDITY_PENDING_NORMAL)
            && state.referenceHumiditySnapshot == null) {
        logWarn("Inconsistent state: ${state.humidityState} with no reference snapshot. Resetting to NORMAL.")
        state.humidityState = HUMIDITY_NORMAL
        state.pendingStateSince = null
    }

    // Consistency check: if humidity is NORMAL but we think we control the fan, turn it off
    if (state.humidityState == HUMIDITY_NORMAL && state.fanTurnedOnByApp) {
        logWarn("Inconsistent state detected: humidity NORMAL but fanTurnedOnByApp=true. Turning off fan.")
        turnOffFan()
    }

    // Consistency check: if humidity is HIGH and we should control the fan but don't
    if (isHumidityHigh() && !state.fanTurnedOnByApp && !isRestricted()) {
        String fanState = fanSwitch.currentValue("switch")
        if (fanState == "on") {
            // Fan is already on (e.g. turned on manually or by another app) - adopt control
            logInfo("Humidity is HIGH and fan is already ON - adopting control of fan")
            state.fanTurnedOnByApp = true
            if (!state.lastHumidityEventTime) state.lastHumidityEventTime = now()
        }
        // A fan that is off stays off: someone turned it off by hand, or another automation's
        // off was left standing. Saving settings or a code push must not undo that.
    }

    // Re-derive the max fan run timer (its timer was killed by unschedule())
    serviceMaxFanRunTimer()

    // Initial evaluation to sync state
    evaluateHumidityStateMachine()

    logCfg("${APP_NAME} initialized. Humidity: ${state.humidityState}, Fan controlled by app: ${state.fanTurnedOnByApp}")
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

// ==================== Event Handlers ====================

// A one-shot runIn that fell due while the hub was down is dropped, so re-derive
// every timer from its persisted start time. With a dead bathroom sensor no event
// would ever do it, and the max-run safety off would never fire.
void systemStartHandler(evt) {
    checkVersion()
    logInfo("Hub startup detected - re-deriving timers")
    servicePendingTransition()
    servicePhysicalRunFloor()
    serviceMaxFanRunTimer()
    if (state.pendingCommand == "on") runIn(switchVerificationTimeout as Integer, "verifyFanOn")
    else if (state.pendingCommand == "off") runIn(switchVerificationTimeout as Integer, "verifyFanOff")
}

void humidityReportHandler(evt) {
    Map times = (state.humidityReportAt ?: [:]) as Map
    times[evt.deviceId as String] = now()
    state.humidityReportAt = times
    // A repeat reaches only this handler; it can bring a sensor back, so evaluate.
    if (!evt.isStateChange) evaluateHumidityStateMachine()
}

// A valid sensor's timeout passed with no event: re-evaluate without it.
void validityExpired() {
    checkVersion()
    evaluateHumidityStateMachine()
}

// Drop removed sensors. A sensor with no record counts from its humidity's last change, so
// one that stopped reporting before the record existed gets no extra time.
private void pruneHumidityReportTimes() {
    Set ids = ((bathroomHumiditySensors ?: []) + (referenceHumiditySensors ?: [])).collect { it.id as String } as Set
    state.humidityReportAt = ((state.humidityReportAt ?: [:]) as Map).findAll { k, v -> ids.contains(k as String) }
}

private Long sensorLastHumidityReport(DeviceWrapper sensor) {
    Long recorded = ((state.humidityReportAt ?: [:]) as Map)[sensor.id as String] as Long
    return lastHumidityReport(recorded, sensor.currentState("humidity")?.date?.time)
}

void bathroomHumidityHandler(evt) {
    checkVersion()
    logEvt("Bathroom humidity event from ${evt.device}: ${evt.value}%")
    state.lastHumidityEventTime = now()
    // The median across bathroom sensors, so fast-climb and excessive-change compare like with like.
    BigDecimal median = medianOf(humidityValues(validSensors(ROLE_BATHROOM, evt.device as DeviceWrapper)))
    recordBathroomSample(median != null ? median : evt.value as BigDecimal)

    // Reset max fan run timer on every humidity event if fan is running
    if (restartsMaxRunWindow(state.fanTurnedOnByApp as boolean, isHumidityHigh() as boolean)) {
        resetMaxFanRunTimer()
    }

    evaluateHumidityStateMachine(evt.device)
}

private void recordBathroomSample(BigDecimal value) {
    Integer slopeWin = (slopeWindowSeconds != null ? slopeWindowSeconds : DEFAULT_SLOPE_WINDOW_SECONDS) as Integer
    Integer burstWin = (burstWindowSeconds != null ? burstWindowSeconds : DEFAULT_BURST_WINDOW_SECONDS) as Integer
    state.bathroomSamples = appendSample(
        (state.bathroomSamples ?: []) as List,
        now(),
        value,
        Math.max(slopeWin, burstWin) * 1000L,
        SAMPLE_BUFFER_CAP
    )
}


void referenceHumidityHandler(evt) {
    checkVersion()
    logEvt("Reference humidity event from ${evt.device}: ${evt.value}%")
    // Reference sensor events don't reset the max fan timer, but we still evaluate
    evaluateHumidityStateMachine(evt.device)
}

void fanSwitchHandler(evt) {
    checkVersion()
    logEvt("Fan switch changed to ${evt.value}")

    // Any switch event resolves a pending verification — the verifyFan*
    // timer is only a fallback for missed events. Unschedule both timers
    // on every event: a no-op when nothing was scheduled, defensive when
    // the device emitted the opposite of the pending command.
    unschedule("verifyFanOn")
    unschedule("verifyFanOff")

    if (evt.value == "on") {
        if (state.pendingCommand == "on") {
            logInfo("Fan verified ON")
            state.pendingCommand = null
        } else if (state.pendingCommand == "off") {
            // We requested OFF but the switch went ON — externally countermanded.
            // The fan is now another source's, not ours.
            logInfo("Pending OFF countermanded by external ON event - clearing")
            state.fanTurnedOnByApp = false
            state.pendingCommand = null
        } else if (evt.type == "physical") {
            // Physical on (not a hub command) with no app activity in flight — arm the run floor.
            armPhysicalRunFloor()
        }
        // else: external (non-physical) on with no pending command — leave state alone
    } else if (evt.value == "off") {
        // Any off event clears the physical floor and any deferred automation off,
        // regardless of source. A human off is honored immediately; an automation off
        // arrived via requestFanOff()/turnOffFan() so the floor is already satisfied
        // (or this is the deferred off being executed now).
        cancelPhysicalRunFloor("fan went off")

        if (state.pendingCommand == "off") {
            logInfo("Fan verified OFF")
            state.fanTurnedOnByApp = false
            state.pendingCommand = null
            return
        }
        Boolean wanted = state.fanTurnedOnByApp || state.pendingCommand == "on"
        String action = fanOffAction(evt.type == "physical", wanted as boolean, isHumidityHigh() as boolean,
                                     isRestricted() as boolean, state.lastReassertAt as Long, now(), REASSERT_GAP_MS)
        if (state.pendingCommand == "on") {
            // We requested ON but the switch went OFF — externally countermanded.
            logInfo("Pending ON countermanded by external OFF event - clearing")
        } else if (state.fanTurnedOnByApp && action == "release") {
            logInfo("Fan turned off externally - clearing app control flag")
        }
        state.fanTurnedOnByApp = false
        state.pendingCommand = null
        if (action == "reassert") {
            logInfo("Fan turned off by another source while humidity is high - turning it back on")
            state.lastReassertAt = now()
            reassertFan()
        } else if (action == "throttled") {
            logWarn("Fan turned off again within 5 minutes of being turned back on - left off")
        }
    }
}

// ── Core (pure) ───────────────────────────────────────────────────────
// Self-contained: arguments in, values out. tests/test-humidity-fan-controller-core.groovy
// parses and runs this block off-hub.

// What an off event on the fan means when it is not this app's own off.
// 'reassert': a digital off while humidity is high, the app wants the fan on and is not
// restricted; 'throttled': the same within gapMs of the last re-assertion; 'release':
// anything else, including every physical off (not a hub command: a wall press, or the
// device turning itself off), which is always honored.
@CompileStatic
static String fanOffAction(boolean physical, boolean wanted, boolean high, boolean restricted,
                           Long lastReassertAt, long nowMs, long gapMs) {
    if (physical || !wanted || !high || restricted) return 'release'
    if (lastReassertAt != null && nowMs - lastReassertAt < gapMs) return 'throttled'
    return 'reassert'
}

// The rise from the previous bathroom sample to the latest when it is at least threshold,
// else null; a threshold of 0 disables. Samples are [ms, %RH median] in both comparison
// modes, so the threshold stays in %RH when dew point drives the thresholds.
@CompileStatic
static BigDecimal excessiveRise(List samples, BigDecimal threshold) {
    if (threshold == null || threshold <= 0G || samples == null || samples.size() < 2) return null
    BigDecimal last = (BigDecimal) ((Number) ((List) samples[samples.size() - 1])[1])
    BigDecimal prev = (BigDecimal) ((Number) ((List) samples[samples.size() - 2])[1])
    BigDecimal rise = last - prev
    return rise >= threshold ? rise : null
}

// What a fan verification timer finds. 'stale' when the command it checks is no longer the
// pending one: unschedule() cannot stop a run already waiting for the app, so a verification
// due as the app sends the opposite command, or as the switch event lands, still runs.
// Otherwise 'verified' when the switch shows the command, else 'failed'.
@CompileStatic
static String verifyOutcome(String pendingCommand, String command, String switchState) {
    if (pendingCommand != command) return 'stale'
    return switchState == command ? 'verified' : 'failed'
}

// Whether a bathroom humidity event restarts the max fan run window. Only while the app's fan
// is meant to run: after a failed off the state is NORMAL with the fan still app-owned, and a
// restart there would keep postponing the safety off for as long as the sensors report.
@CompileStatic
static boolean restartsMaxRunWindow(boolean appFan, boolean high) {
    return appFan && high
}

// Whether a sensor's humidity is fresh: its last report is the later of the recorded report
// time (every report, repeats included) and the humidity state's date (the last change of
// value). Other attributes, such as temperature or battery, never count.
@CompileStatic
static Long lastHumidityReport(Long recordedMs, Long changedMs) {
    return recordedMs == null ? changedMs : (changedMs == null ? recordedMs : Math.max(recordedMs, changedMs))
}

@CompileStatic
static boolean humidityFresh(Long recordedMs, Long changedMs, long nowMs, long timeoutMs) {
    Long last = lastHumidityReport(recordedMs, changedMs)
    return last != null && last > nowMs - timeoutMs
}

// Median of a list; null when empty. Two values give their mean.
@CompileStatic
static BigDecimal medianOf(List<BigDecimal> values) {
    if (values == null || values.isEmpty()) return null
    List<BigDecimal> v = new ArrayList<BigDecimal>(values)
    Collections.sort(v)
    int n = v.size()
    int mid = (int) (n / 2)
    if (n % 2 == 1) return v.get(mid)
    return v.get(mid - 1).add(v.get(mid)).divide(new BigDecimal(2))
}

// Pure: prune samples older than (nowMs - maxWindowMs), append (nowMs, value),
// then cap the buffer. Used by the dynamic recordBathroomSample wrapper.
@CompileStatic
static List appendSample(List samples, long nowMs, BigDecimal value, long maxWindowMs, int cap) {
    long cutoff = nowMs - maxWindowMs
    List pruned = []
    for (Object s : samples) {
        List entry = (List) s
        if (((Number) entry[0]).longValue() >= cutoff) {
            pruned.add(entry)
        }
    }
    pruned.add([nowMs, value])
    int n = pruned.size()
    if (n > cap) {
        return pruned.subList(n - cap, n)
    }
    return pruned
}

// Pure: combined burst+slope detector. Returns true iff at least
// burstCount samples lie within burstWin seconds of nowMs AND the slope
// across the last burstCount samples (within slopeWin seconds) is
// >= slopeThresh %RH/min. Caller passes settings + state snapshot.
@CompileStatic
static boolean computeFastClimb(List samples, long nowMs,
                                        BigDecimal slopeThresh, int burstCount,
                                        int burstWin, int slopeWin) {
    if (slopeThresh <= 0G) return false
    if (burstCount < 2) return false
    if (samples.size() < burstCount) return false

    long burstCutoff = nowMs - burstWin * 1000L
    int recent = 0
    for (Object s : samples) {
        List entry = (List) s
        if (((Number) entry[0]).longValue() >= burstCutoff) recent++
    }
    if (recent < burstCount) return false

    long slopeCutoff = nowMs - slopeWin * 1000L
    List slopeSamples = []
    for (Object s : samples) {
        List entry = (List) s
        if (((Number) entry[0]).longValue() >= slopeCutoff) slopeSamples.add(entry)
    }
    int n = slopeSamples.size()
    if (n < burstCount) return false

    List firstEntry = (List) slopeSamples[n - burstCount]
    List lastEntry = (List) slopeSamples[n - 1]
    long spanMs = ((Number) lastEntry[0]).longValue() - ((Number) firstEntry[0]).longValue()
    if (spanMs <= 0L) return false

    BigDecimal spanMin = (spanMs as BigDecimal) / 60000.0G
    BigDecimal slope = (((Number) lastEntry[1]) as BigDecimal) - (((Number) firstEntry[1]) as BigDecimal)
    slope = slope / spanMin
    return slope >= slopeThresh
}

// Magnus-Tetens dew point, a = 17.67, b = 243.5: Td = (b·γ)/(a−γ), γ = ln(RH/100) + a·T/(b+T).
// Returns null on invalid inputs (RH ≤ 0 or > 100, missing).
@CompileStatic
static BigDecimal computeDewPoint(BigDecimal humidityPct, BigDecimal tempC) {
    double magnusA = 17.67d, magnusB = 243.5d
    if (humidityPct == null || tempC == null) return null
    if (humidityPct <= 0G || humidityPct > 100G) return null
    double rh = humidityPct.doubleValue() / 100.0d
    double t = tempC.doubleValue()
    double gamma = Math.log(rh) + (magnusA * t) / (magnusB + t)
    double denom = magnusA - gamma
    if (denom == 0.0d) return null
    double td = (magnusB * gamma) / denom
    return new BigDecimal(td).setScale(2, java.math.RoundingMode.HALF_UP)
}

// The dew-point formula and thresholds are °C; sensors report in the hub's scale.
@CompileStatic
static BigDecimal toCelsius(BigDecimal temp, String scale) {
    if (temp == null || scale != "F") return temp
    return (temp - 32G) * 5G / 9G
}

// ── End core ──────────────────────────────────────────────────────────

void occupancyHandler(evt) {
    checkVersion()
    logEvt("Occupancy motion event from ${evt.device}: ${evt.value}")
    state.lastMotionActiveTime = now()
}

void restrictionSwitchHandler(evt) {
    checkVersion()
    logEvt("Restriction switch ${evt.device} changed to ${evt.value}")

    Boolean nowRestricted = isRestricted()

    if (nowRestricted && state.fanTurnedOnByApp) {
        // Restriction activated and we have the fan on - turn it off. Smoke or CO
        // overrides the physical-run floor, as the max fan run time does.
        if (safetyAlarm()) {
            logInfo("Smoke or CO detected - turning off fan")
            turnOffFan()
        } else {
            logInfo("Restriction activated - turning off fan")
            requestFanOff("restriction activated")
        }
    } else if (!nowRestricted && isHumidityHigh()) {
        // Restriction lifted and humidity is high - turn fan on
        logInfo("Restriction lifted while humidity is high - turning on fan")
        turnOnFan()
    }
}

// ==================== Humidity State Machine ====================

private void evaluateHumidityStateMachine(DeviceWrapper reportingDevice = null) {
    servicePhysicalRunFloor()
    serviceMaxFanRunTimer()
    // bathroomHumidity / referenceHumidity are the comparison metric for the
    // current mode — %RH in default mode, °C dew point when useDewPoint is on.
    // Layer 1: which sensors are valid. Layer 2: their values, the median for the relative
    // thresholds and the highest bathroom value for the absolute high.
    List bathValid = validSensors(ROLE_BATHROOM, reportingDevice)
    List refValid = validSensors(ROLE_REFERENCE, reportingDevice)
    trackValidity(ROLE_BATHROOM, bathValid)
    trackValidity(ROLE_REFERENCE, refValid)
    scheduleValidityCheck(bathValid, refValid)
    List<BigDecimal> bathValues = metricValues(bathValid)
    BigDecimal bathroomHumidity = medianOf(bathValues)
    BigDecimal bathroomPeak = bathValues ? bathValues.max() : null
    BigDecimal referenceHumidity = medianOf(metricValues(refValid))
    String unit = metricUnit()

    if (bathroomHumidity == null) {
        logWarn("No active bathroom sensors - skipping ${metricLabel()} evaluation")
        return
    }

    String oldState = state.humidityState
    logDebug("Humidity state machine: state=${oldState}, bathroom=${bathroomHumidity}${unit} (median), ${bathroomPeak}${unit} (max), reference=${referenceHumidity}${unit} (median)")

    switch (state.humidityState) {
        case HUMIDITY_NORMAL:
            if (referenceHumidity == null && bathroomPeak <= effectiveAbsoluteHigh()) {
                logWarn("No active reference sensors - cannot evaluate activation threshold")
                return
            }
            evaluateNormalState(bathroomHumidity, bathroomPeak, referenceHumidity ?: effectiveAbsoluteLow())
            break
        case HUMIDITY_PENDING_HIGH:
            if (referenceHumidity == null && bathroomPeak <= effectiveAbsoluteHigh()) {
                logInfo("Reference sensors lost during activation delay - returning to NORMAL")
                unschedule("delayedTransitionToHigh")
                state.pendingStateSince = null
                state.referenceHumiditySnapshot = null
                transitionHumidityState(HUMIDITY_NORMAL)
                return
            }
            evaluatePendingHighState(bathroomHumidity, bathroomPeak, referenceHumidity ?: effectiveAbsoluteLow())
            break
        case HUMIDITY_HIGH:
            evaluateHighState(bathroomHumidity, bathroomPeak, referenceHumidity)
            break
        case HUMIDITY_PENDING_NORMAL:
            evaluatePendingNormalState(bathroomHumidity, bathroomPeak, referenceHumidity)
            break
        default:
            logWarn("Unknown humidity state: ${state.humidityState}, resetting to NORMAL")
            transitionHumidityState(HUMIDITY_NORMAL)
    }
}

private void evaluateNormalState(BigDecimal bathroomHumidity, BigDecimal bathroomPeak, BigDecimal referenceHumidity) {
    boolean fastClimb = isFastClimb()
    if (isAboveActivationThreshold(bathroomHumidity, bathroomPeak, referenceHumidity, fastClimb)) {
        // Snapshot the reference humidity at activation time
        state.referenceHumiditySnapshot = referenceHumidity

        String bypass = delayBypass(bathroomHumidity, bathroomPeak, fastClimb, false)
        if (bypass) {
            goHighNow(bypass)
            return
        }

        String reason = getActivationReason(bathroomHumidity, bathroomPeak, referenceHumidity)
        logInfo("Humidity above activation threshold: ${reason} - starting ${activationDelay}s delay")
        state.pendingStateSince = now()

        transitionHumidityState(HUMIDITY_PENDING_HIGH)

        // Schedule the delayed transition to HIGH
        runIn(activationDelay as Integer, "delayedTransitionToHigh")
    }
}

private void evaluatePendingHighState(BigDecimal bathroomHumidity, BigDecimal bathroomPeak, BigDecimal referenceHumidity) {
    boolean fastClimb = isFastClimb()
    if (!isAboveActivationThreshold(bathroomHumidity, bathroomPeak, referenceHumidity, fastClimb)) {
        // Humidity dropped - cancel pending activation
        logInfo("Humidity dropped during activation delay - returning to NORMAL")
        unschedule("delayedTransitionToHigh")
        state.pendingStateSince = null
        state.referenceHumiditySnapshot = null
        transitionHumidityState(HUMIDITY_NORMAL)
        return
    }

    String bypass = delayBypass(bathroomHumidity, bathroomPeak, fastClimb, true)
    if (bypass) {
        goHighNow(bypass)
        return
    }

    // Still above threshold - re-derive due-ness and complete-or-re-arm the
    // transition timer, so a lost callback self-heals on this event.
    servicePendingTransition()
}

// Why the activation delay can be skipped on this reading, or null. Absolute-high counts
// only mid-pending, as before; from NORMAL that reading starts the delay. Excessive-change
// covers one-shot jumps from slow sensors that fast-climb (≥ burstEventCount samples) misses.
private String delayBypass(BigDecimal bathroomMetric, BigDecimal bathroomPeak, boolean fastClimb, boolean pending) {
    String unit = metricUnit()
    BigDecimal absHigh = effectiveAbsoluteHigh()
    if (pending && bathroomPeak > absHigh) {
        return "${metricLabel().capitalize()} ${bathroomPeak}${unit} (highest sensor) above absolute high ${absHigh}${unit}"
    }
    BigDecimal threshold = (excessiveChangeThreshold ?: DEFAULT_EXCESSIVE_CHANGE_THRESHOLD) as BigDecimal
    BigDecimal rise = excessiveRise((state.bathroomSamples ?: []) as List, threshold)
    if (rise != null) return "Excessive humidity change (bath=${bathroomMetric}${unit}, Δ=${rise}%RH)"
    if (fastClimb) return "Fast humidity climb detected (bath=${bathroomMetric}${unit})"
    return null
}

private void goHighNow(String reason) {
    logInfo("${reason} - bypassing activation delay")
    unschedule("delayedTransitionToHigh")
    state.pendingStateSince = null
    transitionHumidityState(HUMIDITY_HIGH)
    onHumidityBecameHigh()
}

void delayedTransitionToHigh() {
    checkVersion()
    if (state.humidityState != HUMIDITY_PENDING_HIGH) {
        logDebug("delayedTransitionToHigh called but state is ${state.humidityState}, ignoring")
        return
    }

    // Trust the event-driven pattern: if we're still PENDING_HIGH, no event cancelled us,
    // which means conditions remained above threshold throughout the delay period.
    logInfo("Activation delay completed - transitioning to HIGH")

    state.pendingStateSince = null
    transitionHumidityState(HUMIDITY_HIGH)

    // React to state change: turn on fan if not restricted
    onHumidityBecameHigh()
}

private void evaluateHighState(BigDecimal bathroomHumidity, BigDecimal bathroomPeak, BigDecimal liveReference) {
    if (isBelowDeactivationThreshold(bathroomHumidity, bathroomPeak, liveReference)) {
        String reason = getDeactivationReason(bathroomHumidity, liveReference)
        logInfo("Humidity below deactivation threshold: ${reason} - starting ${deactivationDelay}s delay")

        state.pendingStateSince = now()
        transitionHumidityState(HUMIDITY_PENDING_NORMAL)

        // Schedule the delayed transition to NORMAL
        runIn(deactivationDelay as Integer, "delayedTransitionToNormal")
    }
}

private void evaluatePendingNormalState(BigDecimal bathroomHumidity, BigDecimal bathroomPeak, BigDecimal liveReference) {
    if (!isBelowDeactivationThreshold(bathroomHumidity, bathroomPeak, liveReference)) {
        // Humidity rose - cancel pending deactivation
        logInfo("Humidity rose during deactivation delay - returning to HIGH")
        unschedule("delayedTransitionToNormal")
        state.pendingStateSince = null
        transitionHumidityState(HUMIDITY_HIGH)

        // React to state change: turn on fan if not restricted - no delayed activation
        onHumidityBecameHigh()
        return
    }

    // Still below threshold - re-derive due-ness and complete-or-re-arm the
    // transition timer, so a lost callback self-heals on this event.
    servicePendingTransition()
}

void delayedTransitionToNormal() {
    checkVersion()
    if (state.humidityState != HUMIDITY_PENDING_NORMAL) {
        logDebug("delayedTransitionToNormal called but state is ${state.humidityState}, ignoring")
        return
    }

    // Trust the event-driven pattern: if we're still PENDING_NORMAL, no event cancelled us,
    // which means conditions remained below threshold throughout the delay period.
    logInfo("Deactivation delay completed - transitioning to NORMAL")

    state.pendingStateSince = null
    state.referenceHumiditySnapshot = null
    transitionHumidityState(HUMIDITY_NORMAL)

    // React to state change: turn off fan if we turned it on
    onHumidityBecameNormal()
}

private void transitionHumidityState(String newState) {
    String oldState = state.humidityState
    state.humidityState = newState
    if (newState == HUMIDITY_NORMAL) state.lastReassertAt = null   // each episode starts with no throttle

    if (oldState != newState) {
        logInfo("Humidity state: ${oldState} -> ${newState}")
        syncHighHumiditySwitch()
    }
}

// Ensure the pending-state transition timer is armed. Called from initialize()
// AND from the tail of each pending-state evaluation, so a callback lost to a
// crash, a missed schedule, or a code push self-heals on the next event rather
// than stranding the app. Idempotent: each call re-derives the remaining time
// from the fixed pendingStateSince, so repeated calls target the same deadline
// (completion can lag it by ~1s from runIn's whole-second rounding). Does not
// perform the transition — the delayedTransitionTo* callbacks remain that path.
private void servicePendingTransition() {
    if (state.pendingStateSince == null) {
        return
    }

    Long pendingSince = state.pendingStateSince as Long
    Long elapsedMs = now() - pendingSince

    switch (state.humidityState) {
        case HUMIDITY_PENDING_HIGH:
            Long activationDelayMs = (activationDelay as Integer) * 1000
            Long remainingMs = activationDelayMs - elapsedMs
            if (remainingMs > 0) {
                Integer remainingSeconds = (remainingMs.intdiv(1000) as Integer) + 1  // Round up
                logSched("Servicing activation timer: ${remainingSeconds}s remaining")
                runIn(remainingSeconds, "delayedTransitionToHigh")
            } else {
                logSched("Activation delay elapsed - triggering transition now")
                runIn(1, "delayedTransitionToHigh")
            }
            break

        case HUMIDITY_PENDING_NORMAL:
            Long deactivationDelayMs = (deactivationDelay as Integer) * 1000
            Long remainingMsDeact = deactivationDelayMs - elapsedMs
            if (remainingMsDeact > 0) {
                Integer remainingSeconds = (remainingMsDeact.intdiv(1000) as Integer) + 1  // Round up
                logSched("Servicing deactivation timer: ${remainingSeconds}s remaining")
                runIn(remainingSeconds, "delayedTransitionToNormal")
            } else {
                logSched("Deactivation delay elapsed - triggering transition now")
                runIn(1, "delayedTransitionToNormal")
            }
            break
    }
}

// ==================== Humidity Threshold Logic ====================

private Boolean isAboveActivationThreshold(BigDecimal bathroomHumidity, BigDecimal bathroomPeak, BigDecimal referenceHumidity, boolean fastClimb) {
    // Never activate if below absolute low threshold + tolerance
    BigDecimal activationFloor = effectiveAbsoluteLow() + effectiveAbsoluteLowTolerance()
    if (bathroomHumidity < activationFloor) {
        logDebug("Below activation floor (${activationFloor}${metricUnit()}) - not activating")
        return false
    }

    // Activate if any valid bathroom sensor is above the absolute high: a shower is on
    if (bathroomPeak > effectiveAbsoluteHigh()) {
        return true
    }

    // Activate if bathroom > reference + high offset
    BigDecimal highThreshold = referenceHumidity + effectiveHighOffset()
    if (bathroomHumidity > highThreshold) {
        return true
    }

    // Activate on fast humidity climb (rate-of-change). Bathroom samples and
    // slope are %RH-based regardless of comparison mode — fast-climb stays
    // a leading indicator on raw RH even when thresholds are dew-point.
    return fastClimb
}

// Burst + slope detector: returns true only when BOTH conditions hold —
// (a) at least burstEventCount bathroom events in the last burstWindowSeconds,
// (b) slope across the last burstEventCount samples (within slopeWindowSeconds)
// is ≥ slopeActivationThreshold %RH/min. Combined-AND keeps false-positive
// rate low while catching the fast-onset shower bursts (~75% of episodes in
// 30-day data).
private Boolean isFastClimb() {
    // Occupancy gate: if any sensors are configured, block the bypass when
    // none has been active within the window. No sensors = always armed.
    if (occupancySensors && !isOccupiedRecently()) {
        logDebug("Fast-climb blocked by occupancy gate")
        return false
    }

    // Treat unset prefs as the defined defaults; only an explicit 0 disables.
    BigDecimal slopeThresh = (slopeActivationThreshold != null ? slopeActivationThreshold : DEFAULT_SLOPE_ACTIVATION_THRESHOLD) as BigDecimal
    Integer burstCount = (burstEventCount != null ? burstEventCount : DEFAULT_BURST_EVENT_COUNT) as Integer
    Integer burstWin = (burstWindowSeconds != null ? burstWindowSeconds : DEFAULT_BURST_WINDOW_SECONDS) as Integer
    Integer slopeWin = (slopeWindowSeconds != null ? slopeWindowSeconds : DEFAULT_SLOPE_WINDOW_SECONDS) as Integer
    return computeFastClimb(
        (state.bathroomSamples ?: []) as List,
        now(),
        slopeThresh,
        burstCount,
        burstWin,
        slopeWin
    )
}

private Boolean isOccupiedRecently() {
    // Currently-active sensor counts immediately, even if we never received
    // a motion.active event (e.g. first run after install).
    if (occupancySensors.any { it.currentValue("motion") == "active" }) return true
    Long lastMotion = (state.lastMotionActiveTime ?: 0L) as Long
    if (lastMotion <= 0L) return false
    Integer winSec = (occupancyWindowSeconds != null ? occupancyWindowSeconds : DEFAULT_OCCUPANCY_WINDOW_SECONDS) as Integer
    return (now() - lastMotion) <= winSec * 1000L
}


// The snapshot stores whichever metric was active at activation time —
// %RH in default mode, °C dew point when useDewPoint was on. Toggling the
// mode mid-cycle is not supported; the snapshot is cleared on deactivation.
private BigDecimal getEffectiveReferenceSnapshot() {
    return (state.referenceHumiditySnapshot ?: effectiveAbsoluteLow()) as BigDecimal
}

private Boolean isBelowDeactivationThreshold(BigDecimal bathroomHumidity, BigDecimal bathroomPeak, BigDecimal liveReference) {
    // Never deactivate while any valid bathroom sensor is above the absolute high
    if (bathroomPeak > effectiveAbsoluteHigh()) {
        return false
    }

    // Floor = max(snapshot, live): bathroom can't dry below outside if it rises mid-cycle.
    BigDecimal snapshot = getEffectiveReferenceSnapshot()
    BigDecimal effectiveReference = (liveReference != null && liveReference > snapshot) ? liveReference : snapshot
    BigDecimal normalThreshold = effectiveReference + effectiveNormalOffset()

    // Deactivate if below absolute low threshold - tolerance
    BigDecimal deactivationFloor = effectiveAbsoluteLow() - effectiveAbsoluteLowTolerance()
    if (bathroomHumidity < deactivationFloor) {
        return true
    }

    return bathroomHumidity < normalThreshold
}

private String getActivationReason(BigDecimal bathroomHumidity, BigDecimal bathroomPeak, BigDecimal referenceHumidity) {
    String u = metricUnit()
    BigDecimal absHigh = effectiveAbsoluteHigh()
    if (bathroomPeak > absHigh) {
        return "bathroom ${bathroomPeak}${u} (highest sensor) > absolute high ${absHigh}${u}"
    }
    BigDecimal offset = effectiveHighOffset()
    BigDecimal highThreshold = referenceHumidity + offset
    return "bathroom ${bathroomHumidity}${u} > (reference ${referenceHumidity}${u} + ${offset}${u}) = ${highThreshold}${u}"
}

private String getDeactivationReason(BigDecimal bathroomHumidity, BigDecimal liveReference) {
    String u = metricUnit()
    BigDecimal deactivationFloor = effectiveAbsoluteLow() - effectiveAbsoluteLowTolerance()
    if (bathroomHumidity < deactivationFloor) {
        return "bathroom ${bathroomHumidity}${u} < deactivation floor ${deactivationFloor}${u}"
    }
    BigDecimal snapshot = getEffectiveReferenceSnapshot()
    Boolean useLive = liveReference != null && liveReference > snapshot
    BigDecimal effectiveReference = useLive ? liveReference : snapshot
    String floorLabel = useLive ? "live ref" : "snapshot"
    BigDecimal offset = effectiveNormalOffset()
    BigDecimal normalThreshold = effectiveReference + offset
    return "bathroom ${bathroomHumidity}${u} < (${floorLabel} ${effectiveReference}${u} + ${offset}${u}) = ${normalThreshold}${u}"
}

private Boolean isHumidityHigh() {
    return state.humidityState == HUMIDITY_HIGH || state.humidityState == HUMIDITY_PENDING_NORMAL
}

// ==================== Fan Control (Reactions to Events) ====================

private void onHumidityBecameHigh() {
    if (isRestricted()) {
        logDebug("Humidity became HIGH but restricted - not turning on fan")
        return
    }

    turnOnFan()
}

private void onHumidityBecameNormal() {
    if (state.fanTurnedOnByApp) {
        requestFanOff("humidity normalized")
    } else {
        logDebug("Humidity became NORMAL but fan was not turned on by app - leaving it alone")
    }
}

private void turnOnFan() {
    logCmd("Turning on fan")

    state.fanTurnedOnByApp = true
    state.pendingCommand = "on"
    fanSwitch.on()

    // Cancel any pending verification for the opposite state
    unschedule("verifyFanOff")
    runIn(switchVerificationTimeout as Integer, "verifyFanOn")

    // Start max fan run timer
    scheduleMaxFanRunTimer()
}

// Turns the fan back on after another source turned it off. Unlike turnOnFan(), the
// max fan run window keeps its start: a re-assertion is not a humidity event.
private void reassertFan() {
    logCmd("Turning fan back on")
    state.fanTurnedOnByApp = true
    state.pendingCommand = "on"
    fanSwitch.on()
    runIn(switchVerificationTimeout as Integer, "verifyFanOn")
    if (isMaxFanRunTimeEnabled() && state.maxFanRunSince == null) scheduleMaxFanRunTimer()
    else serviceMaxFanRunTimer()
}

void verifyFanOn() {
    checkVersion()
    // Fires only when no switch event arrived within the verification
    // window (fanSwitchHandler unschedules this on any event). If the
    // device's current value is "on" anyway, the event was missed or
    // the switch was already on (sendEvent dedup) — treat as verified.
    String switchState = fanSwitch.currentValue("switch")
    String outcome = verifyOutcome(state.pendingCommand as String, "on", switchState)

    if (outcome == "stale") {
        logDebug("Fan ON verification skipped - pending command is now ${state.pendingCommand}")
    } else if (outcome == "verified") {
        logInfo("Fan verified ON (timeout check)")
        state.pendingCommand = null
    } else {
        logError("Fan failed to turn on after ${switchVerificationTimeout} seconds (no event received)")
        state.fanTurnedOnByApp = false
        sendNotification("ERROR: ${fanSwitch.displayName} failed to turn on!")
        state.pendingCommand = null
    }
}

private void turnOffFan() {
    logCmd("Turning off fan")

    state.pendingCommand = "off"
    state.remove("safetyOffResends")
    fanSwitch.off()

    // Cancel max fan run timer and any pending verification for the opposite state
    cancelMaxFanRunTimer()
    unschedule("verifyFanOn")

    runIn(switchVerificationTimeout as Integer, "verifyFanOff", [misfire: "ignore"])
}

void verifyFanOff() {
    checkVersion()
    // Same pattern as verifyFanOn — only fires when no switch event arrived
    // within the verification window.
    String switchState = fanSwitch.currentValue("switch")
    String outcome = verifyOutcome(state.pendingCommand as String, "off", switchState)

    if (outcome == "stale") {
        logDebug("Fan OFF verification skipped - pending command is now ${state.pendingCommand}")
    } else if (outcome == "verified") {
        logInfo("Fan verified OFF (timeout check)")
        state.fanTurnedOnByApp = false
        state.pendingCommand = null
        state.remove("safetyOffResends")
    } else {
        int resends = (state.safetyOffResends ?: 0) as int
        if (resends == 0) {
            logError("Fan failed to turn off after ${switchVerificationTimeout} seconds (no event received)")
            sendNotification("ERROR: ${fanSwitch.displayName} failed to turn off!")
        }
        // Smoke or CO: the fan-off is a safety action, so it is re-sent until the switch reports off.
        // Coexists with the platform's Command Retry (a per-device opt-in that resends a command the
        // device did not act on): the first resend waits SAFETY_OFF_RESEND_SECONDS after the failed
        // check, each later one as long again, and only while the switch still reports not off; it is
        // the same off the platform would retry, so the two never send opposite commands.
        if (safetyAlarm()) {
            if (resends > 0) {
                if (resends <= 3 || resends % 12 == 0) logWarn("Smoke or CO: fan still reports ${switchState}, sending off again (resend ${resends})")
                fanSwitch.off()
            }
            state.safetyOffResends = resends + 1
            runIn(SAFETY_OFF_RESEND_SECONDS, "verifyFanOff", [misfire: "ignore"])
            return
        }
        if (resends > 0) logWarn("Smoke or CO cleared with the fan still ${switchState}; leaving it to the maximum run time")
        state.remove("safetyOffResends")
        state.pendingCommand = null
        // turnOffFan() cleared the max-run window; arm it again so the safety off still comes.
        scheduleMaxFanRunTimer()
    }
}

// ==================== Max Fan Run Time ====================

private Boolean isMaxFanRunTimeEnabled() {
    return maxFanRunTime && (maxFanRunTime as Integer) > 0
}

private void scheduleMaxFanRunTimer() {
    if (!isMaxFanRunTimeEnabled()) return

    state.maxFanRunSince = now()
    runIn((maxFanRunTime as Integer) * 60, "maxFanRunTimeExpired", [misfire: "ignore"])
    logSched("Max fan run timer scheduled for ${maxFanRunTime} minutes")
}

private void resetMaxFanRunTimer() {
    if (!isMaxFanRunTimeEnabled()) return

    scheduleMaxFanRunTimer()
    logSched("Max fan run timer reset")
}

private void cancelMaxFanRunTimer() {
    unschedule("maxFanRunTimeExpired")
    state.maxFanRunSince = null
}

// Re-derives the max fan run timer from maxFanRunSince, so a lost
// maxFanRunTimeExpired() callback (reboot, crash, unschedule() on save) completes
// or re-arms on the next evaluation. Same pattern as servicePendingTransition().
private void serviceMaxFanRunTimer() {
    if (!isMaxFanRunTimeEnabled() || !state.fanTurnedOnByApp) {
        if (state.maxFanRunSince != null) cancelMaxFanRunTimer()
        return
    }
    // Pre-0.9.7 installs have no maxFanRunSince; the last humidity event was the start.
    if (state.maxFanRunSince == null) state.maxFanRunSince = (state.lastHumidityEventTime ?: now()) as Long

    Long remainingMs = (state.maxFanRunSince as Long) + (maxFanRunTime as Integer) * 60000L - now()
    if (remainingMs > 0) {
        Integer remainingSeconds = (remainingMs.intdiv(1000) as Integer) + 1
        runIn(remainingSeconds, "maxFanRunTimeExpired", [misfire: "ignore"])
        logSched("Max fan run timer serviced: ${remainingSeconds}s remaining")
    } else {
        logSched("Max fan run time elapsed - triggering expiry now")
        runIn(1, "maxFanRunTimeExpired", [misfire: "ignore"])
    }
}

void maxFanRunTimeExpired() {
    checkVersion()
    if (!state.fanTurnedOnByApp) {
        logDebug("Max fan run time expired but fan not controlled by app - ignoring")
        state.maxFanRunSince = null
        return
    }
    // A stale callback from before the window was reset re-arms instead of firing early.
    if (isMaxFanRunTimeEnabled() && state.maxFanRunSince != null && (state.maxFanRunSince as Long) + (maxFanRunTime as Integer) * 60000L - now() > 2000L) {
        serviceMaxFanRunTimer()
        return
    }

    logWarn("Max fan run time (${maxFanRunTime} min) expired without humidity events - turning off fan")
    sendNotification("WARNING: Fan turned off after ${maxFanRunTime} minutes - check humidity sensors")

    // Transition humidity state to NORMAL since we're giving up
    state.pendingStateSince = null
    state.referenceHumiditySnapshot = null
    transitionHumidityState(HUMIDITY_NORMAL)

    // Direct turnOffFan() — Max Fan Run Time is the safety ceiling and overrides
    // the physical-run floor. The fanSwitchHandler will clean up any pending
    // floor state when the off event lands.
    turnOffFan()
}

// ==================== Physical-Run Floor ====================
//
// When the fan turns on without a hub command (evt.type == 'physical': a wall press, or the device itself),
// guarantee a minimum run time before any automation-driven off can take effect.
// A physical off still cancels immediately (fanSwitchHandler 'off' branch
// clears the floor unconditionally). The Max Fan Run Time safety ceiling
// (maxFanRunTimeExpired) bypasses the floor.
//
// Flow:
//   - armPhysicalRunFloor()   : called from fanSwitchHandler on physical-on
//   - cancelPhysicalRunFloor(): called from fanSwitchHandler on any off
//   - requestFanOff(reason)   : wrapper used by automation-side off paths
//                               (humidity-normalize, restriction-enforce). If
//                               the floor is active, defers; the deferred off
//                               fires when physicalRunFloorReached() runs.
//   - physicalRunFloorReached(): runIn callback — honors deferred off if set,
//                                else if no app ownership and fan still on,
//                                turns it off.

private Boolean isPhysicalRunFloorEnabled() {
    return settings.physicalRunTimerEnabled
}

private Boolean isPhysicalRunFloorActive() {
    return state.physicalRunStartedAt != null
}

private void armPhysicalRunFloor() {
    if (!isPhysicalRunFloorEnabled()) {
        logDebug("Physical activation detected but auto-off feature is disabled")
        return
    }
    Integer mins = (settings.physicalRunTimerMinutes ?: DEFAULT_PHYSICAL_RUN_TIMER_MINUTES) as Integer
    state.physicalRunStartedAt = now()
    state.deferredOffReason = null
    unschedule("physicalRunFloorReached")
    runIn(mins * 60, "physicalRunFloorReached")
    logInfo("Physical activation detected — auto-off in ${mins} min (minimum run floor)")
}

private void cancelPhysicalRunFloor(String reason) {
    if (!isPhysicalRunFloorActive() && !state.deferredOffReason) return
    unschedule("physicalRunFloorReached")
    String deferred = state.deferredOffReason
    state.physicalRunStartedAt = null
    state.deferredOffReason = null
    if (deferred) {
        logInfo("Physical-run floor cleared (${reason}); deferred off (${deferred}) abandoned")
    } else {
        logDebug("Physical-run floor cleared (${reason})")
    }
}

// Wrapper for automation-side fan-off requests. When the physical-run floor
// is active, the off is deferred and recorded as state.deferredOffReason;
// physicalRunFloorReached() will fire it when the floor elapses. When no
// floor is active, this is just a passthrough to turnOffFan().
private void requestFanOff(String reason) {
    if (isPhysicalRunFloorActive()) {
        Long remainingMs = physicalRunFloorRemainingMs()
        if (remainingMs > 0) {
            logInfo("Off request from '${reason}' deferred — physical-run floor has ~${remainingMs.intdiv(1000L)}s remaining")
            state.deferredOffReason = reason
            return
        }
        // The floor elapsed but its callback never ran; clear it and honor this off.
        unschedule("physicalRunFloorReached")
        state.physicalRunStartedAt = null
        state.deferredOffReason = null
        logInfo("Physical-run floor already elapsed; executing off request from '${reason}'")
    }
    turnOffFan()
}

private Long physicalRunFloorRemainingMs() {
    Long startedAt = state.physicalRunStartedAt as Long
    Integer mins = (settings.physicalRunTimerMinutes ?: DEFAULT_PHYSICAL_RUN_TIMER_MINUTES) as Integer
    return (startedAt + mins * 60000L) - now()
}

// Re-derives the physical-run floor from physicalRunStartedAt, so a lost
// physicalRunFloorReached() callback (crash, missed schedule, unschedule() on save)
// completes or re-arms on the next evaluation instead of deferring automation offs
// indefinitely. Same pattern as servicePendingTransition().
private void servicePhysicalRunFloor() {
    if (!isPhysicalRunFloorActive()) return
    if (!isPhysicalRunFloorEnabled()) {
        cancelPhysicalRunFloor("feature disabled")
        return
    }
    if (fanSwitch?.currentValue("switch") != "on") {
        cancelPhysicalRunFloor("fan is off")
        return
    }
    Long remainingMs = physicalRunFloorRemainingMs()
    Integer remainingSeconds = remainingMs > 0 ? (remainingMs.intdiv(1000) as Integer) + 1 : 1
    runIn(remainingSeconds, "physicalRunFloorReached")
}

void physicalRunFloorReached() {
    checkVersion()
    String deferred = state.deferredOffReason
    state.physicalRunStartedAt = null
    state.deferredOffReason = null

    if (deferred) {
        // An automation wanted off while the floor was active — honor it now.
        logInfo("Physical-run floor reached; executing deferred OFF (was: ${deferred})")
        turnOffFan()
        return
    }
    if (state.fanTurnedOnByApp) {
        // HFC took ownership during the physical run (humidity went HIGH) and
        // humidity is still managing the fan. Defer to the humidity state
        // machine — when humidity normalizes, onHumidityBecameNormal() will
        // request the off through the normal path (no floor in the way now).
        logDebug("Physical-run floor reached; HFC owns fan, leaving humidity in control")
        return
    }
    // No automation owns the fan, no deferred off pending. This is the original
    // "physical activation, no humidity event ever fired" case — auto-off.
    if (fanSwitch.currentValue("switch") == "on") {
        logInfo("Physical-run floor reached (${settings.physicalRunTimerMinutes ?: DEFAULT_PHYSICAL_RUN_TIMER_MINUTES} min); turning off fan")
        turnOffFan()
    } else {
        logDebug("Physical-run floor reached but fan is already off")
    }
}

// ==================== Restrictions ====================

// HTML-escapes text for paragraph content and single-quoted attributes.
@CompileStatic
static String esc(Object s) { s == null ? '' : s.toString().replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;').replace("'", '&#39;') }

private Boolean safetyAlarm() {
    return (smokeDetectors ?: []).any { it.currentValue("smoke") == "detected" } ||
           (coDetectors ?: []).any { it.currentValue("carbonMonoxide") == "detected" }
}

private Boolean isRestricted() {
    if (safetyAlarm()) {
        logDebug("Restriction: smoke or CO detected")
        return true
    }
    if (restrictionSwitchesMustBeOff) {
        Boolean anyOn = restrictionSwitchesMustBeOff.any { it.currentValue("switch") == "on" }
        if (anyOn) {
            logDebug("Restriction: one or more 'must be off' switches are on")
            return true
        }
    }

    if (restrictionSwitchesMustBeOn) {
        Boolean anyOff = restrictionSwitchesMustBeOn.any { it.currentValue("switch") == "off" }
        if (anyOff) {
            logDebug("Restriction: one or more 'must be on' switches are off")
            return true
        }
    }

    return false
}

// ==================== High Humidity Switch ====================

private void syncHighHumiditySwitch() {
    if (!highHumiditySwitch) {
        return
    }

    Boolean shouldBeOn = isHumidityHigh()
    String currentState = highHumiditySwitch.currentValue("switch")
    String targetState = shouldBeOn ? "on" : "off"

    if (currentState != targetState) {
        if (shouldBeOn) {
            highHumiditySwitch.on()
        } else {
            highHumiditySwitch.off()
        }
        logDebug("High humidity switch set to ${targetState}")
    }
}

// ==================== Status Display ====================

private String getStatusText() {
    StringBuilder status = new StringBuilder()

    // Humidity state
    String humidityState = state.humidityState ?: HUMIDITY_NORMAL
    switch (humidityState) {
        case HUMIDITY_NORMAL:
            status.append("<b style='color:var(--hubitat-success-color, #356700)'>Humidity: NORMAL</b><br/>")
            break
        case HUMIDITY_PENDING_HIGH:
            status.append("<b style='color:var(--hubitat-warning-color, #8a5a00)'>Humidity: PENDING HIGH</b><br/>")
            if (state.pendingStateSince) {
                Long elapsed = (now() - (state.pendingStateSince as Long)).intdiv(1000L) as Long
                Long remaining = (activationDelay as Integer) - elapsed
                if (remaining > 0) {
                    status.append("Activation in: ${remaining}s<br/>")
                }
            }
            break
        case HUMIDITY_HIGH:
            status.append("<b style='color:var(--hubitat-validation-color, #d32f2f)'>Humidity: HIGH</b><br/>")
            break
        case HUMIDITY_PENDING_NORMAL:
            status.append("<b style='color:var(--hubitat-warning-color, #8a5a00)'>Humidity: PENDING NORMAL</b><br/>")
            if (state.pendingStateSince) {
                Long elapsed = (now() - (state.pendingStateSince as Long)).intdiv(1000L) as Long
                Long remaining = (deactivationDelay as Integer) - elapsed
                if (remaining > 0) {
                    status.append("Deactivation in: ${remaining}s<br/>")
                }
            }
            break
    }

    // Current readings with sensor health
    Map bathroomStatus = getSensorStatus(ROLE_BATHROOM)
    Map referenceStatus = getSensorStatus(ROLE_REFERENCE)
    String unit = metricUnit()
    Boolean dpMode = useDewPointMode()
    BigDecimal bathroomMetric = bathroomStatus.metric
    BigDecimal referenceMetric = referenceStatus.metric

    if (bathroomMetric != null) {
        status.append("Bathroom: ${bathroomMetric}${unit}")
        if (dpMode && bathroomStatus.median != null) {
            status.append(" <small>(${bathroomStatus.median}% RH)</small>")
        }
        if (bathroomStatus.total > 1) {
            status.append(" <small>(${bathroomStatus.active}/${bathroomStatus.total} sensors)</small>")
        }
        status.append("<br/>")
    }
    if (bathroomStatus.excluded.size() > 0) {
        status.append("<span style='color:var(--hubitat-warning-color, #8a5a00)'><small>Inactive: ${bathroomStatus.excluded.collect { esc(it) }.join(', ')}</small></span><br/>")
    }

    if (referenceMetric != null) {
        status.append("Reference: ${referenceMetric}${unit}")
        if (dpMode && referenceStatus.median != null) {
            status.append(" <small>(${referenceStatus.median}% RH)</small>")
        }
        if (referenceStatus.total > 1) {
            status.append(" <small>(${referenceStatus.active}/${referenceStatus.total} sensors)</small>")
        }
        status.append("<br/>")
    }
    if (referenceStatus.excluded.size() > 0) {
        status.append("<span style='color:var(--hubitat-warning-color, #8a5a00)'><small>Inactive: ${referenceStatus.excluded.collect { esc(it) }.join(', ')}</small></span><br/>")
    }

    if (state.referenceHumiditySnapshot != null) {
        status.append("Snapshot: ${state.referenceHumiditySnapshot}${unit}<br/>")
    }

    // Fan state
    status.append("<br/>")
    String fanState = fanSwitch?.currentValue("switch") ?: "unknown"
    status.append("Fan: ${fanState.toUpperCase()}")
    if (state.fanTurnedOnByApp) {
        status.append(" (controlled by app)")
        // Show max run timer status
        if (isMaxFanRunTimeEnabled() && state.maxFanRunSince) {
            Long elapsedMin = (now() - (state.maxFanRunSince as Long)).intdiv(60000L) as Long
            Long remainingMin = (maxFanRunTime as Integer) - elapsedMin
            if (remainingMin > 0) {
                status.append(" <small>[auto-off in ${remainingMin}min]</small>")
            }
        }
    }
    status.append("<br/>")

    // Restrictions
    if (isRestricted()) {
        status.append("<span style='color:var(--hubitat-warning-color, #8a5a00)'>⚠ Restrictions active</span><br/>")
    }

    // Sensor warnings
    if (bathroomStatus.active == 0) {
        status.append("<span style='color:var(--hubitat-validation-color, #d32f2f)'>⚠ No active bathroom sensors!</span><br/>")
    }
    if (referenceStatus.active == 0) {
        status.append("<span style='color:var(--hubitat-validation-color, #d32f2f)'>⚠ No active reference sensors!</span><br/>")
    }

    return status.toString()
}

// ==================== Sensor Aggregation ====================

// Layer 1: a sensor is valid when it has reported humidity within its role's timeout.
// Temperature and battery reports don't count. The reporting device is valid on its own event.
private List roleSensors(String role) {
    return ((role == ROLE_REFERENCE ? referenceHumiditySensors : bathroomHumiditySensors) ?: []) as List
}

private long inactivityTimeoutMs(String role) {
    Integer minutes = role == ROLE_REFERENCE
        ? ((referenceInactivityTimeout ?: DEFAULT_REFERENCE_INACTIVITY_TIMEOUT_MINUTES) as Integer)
        : ((sensorInactivityTimeout ?: DEFAULT_SENSOR_INACTIVITY_TIMEOUT_MINUTES) as Integer)
    return minutes * 60000L
}

private List validSensors(String role, DeviceWrapper reportingDevice = null) {
    long timeoutMs = inactivityTimeoutMs(role)
    long t = now()
    return roleSensors(role).findAll { sensor ->
        if (sensor.currentValue("humidity") == null) return false
        if (reportingDevice && sensor.id == reportingDevice.id) return true
        return humidityFresh(sensorLastHumidityReport(sensor as DeviceWrapper), null, t, timeoutMs)
    }
}

// Logs a sensor leaving or rejoining its role's valid set, once per change.
private void trackValidity(String role, List valid) {
    Map invalid = ((state.invalidSensors ?: [:]) as Map).clone() as Map
    Set validIds = valid.collect { it.id as String } as Set
    Set current = roleSensors(role).collect { it.id as String } as Set
    invalid.keySet().findAll { String k -> k.startsWith(role + ":") && !current.contains(k.substring(role.length() + 1)) }
        .each { invalid.remove(it) }
    roleSensors(role).each { sensor ->
        String key = role + ":" + (sensor.id as String)
        boolean ok = validIds.contains(sensor.id as String)
        if (!ok && !invalid[key]) {
            invalid[key] = true
            logWarn("${sensor.displayName}: no humidity report in ${inactivityTimeoutMs(role).intdiv(60000L)} min - left out of the ${role} sensors")
        } else if (ok && invalid[key]) {
            invalid.remove(key)
            logInfo("${sensor.displayName} reports humidity again - back in the ${role} sensors")
        }
    }
    state.invalidSensors = invalid
}

// Re-evaluates when the first valid sensor would expire, so a sensor that goes quiet is left
// out even when no other event arrives.
private void scheduleValidityCheck(List bathValid, List refValid) {
    Long next = null
    [(ROLE_BATHROOM): bathValid, (ROLE_REFERENCE): refValid].each { String role, List valid ->
        long timeoutMs = inactivityTimeoutMs(role)
        valid.each { sensor ->
            Long last = sensorLastHumidityReport(sensor as DeviceWrapper)
            if (last != null && (next == null || last + timeoutMs < next)) next = last + timeoutMs
        }
    }
    if (next == null) {
        unschedule("validityExpired")
        return
    }
    long secs = Math.max(1L, (next - now()).intdiv(1000L) + 1L)
    runIn(secs as Integer, "validityExpired", [overwrite: true, misfire: "ignore"])
}

// Layer 2: the values of valid sensors.
private List<BigDecimal> humidityValues(List sensors) {
    return sensors.collect { it.currentValue("humidity") as BigDecimal }.findAll { it != null }
}

// %RH, or the dew point of each sensor's own (humidity, temperature) pair; a sensor lacking
// either attribute is skipped in dew-point mode.
private List<BigDecimal> metricValues(List sensors) {
    if (!useDewPointMode()) return humidityValues(sensors)
    List<BigDecimal> dewPoints = []
    sensors.each { sensor ->
        BigDecimal dp = computeDewPoint(sensor.currentValue("humidity") as BigDecimal,
                                        toCelsius(sensor.currentValue("temperature") as BigDecimal, location.temperatureScale as String))
        if (dp != null) dewPoints.add(dp)
    }
    return dewPoints
}


private Boolean useDewPointMode() { return settings.useDewPoint as Boolean }

private BigDecimal effectiveHighOffset() {
    return useDewPointMode()
        ? ((dewPointHighOffset ?: DEFAULT_DEWPOINT_HIGH_OFFSET) as BigDecimal)
        : ((highHumidityOffset ?: DEFAULT_HIGH_HUMIDITY_OFFSET) as BigDecimal)
}

private BigDecimal effectiveNormalOffset() {
    return useDewPointMode()
        ? ((dewPointNormalOffset ?: DEFAULT_DEWPOINT_NORMAL_OFFSET) as BigDecimal)
        : ((normalHumidityOffset ?: DEFAULT_NORMAL_HUMIDITY_OFFSET) as BigDecimal)
}

private BigDecimal effectiveAbsoluteHigh() {
    return useDewPointMode()
        ? ((dewPointAbsoluteHigh ?: DEFAULT_DEWPOINT_ABSOLUTE_HIGH) as BigDecimal)
        : ((absoluteHighThreshold ?: DEFAULT_ABSOLUTE_HIGH_THRESHOLD) as BigDecimal)
}

private BigDecimal effectiveAbsoluteLow() {
    return useDewPointMode()
        ? ((dewPointAbsoluteLow ?: DEFAULT_DEWPOINT_ABSOLUTE_LOW) as BigDecimal)
        : ((absoluteLowThreshold ?: DEFAULT_ABSOLUTE_LOW_THRESHOLD) as BigDecimal)
}

private BigDecimal effectiveAbsoluteLowTolerance() {
    return useDewPointMode()
        ? ((dewPointLowTolerance ?: DEFAULT_DEWPOINT_LOW_TOLERANCE) as BigDecimal)
        : ((absoluteLowTolerance ?: DEFAULT_ABSOLUTE_LOW_TOLERANCE) as BigDecimal)
}

private String metricUnit()  { return useDewPointMode() ? "°C" : "%" }
private String metricLabel() { return useDewPointMode() ? "dew point" : "humidity" }

private Map getSensorStatus(String role) {
    List sensors = roleSensors(role)
    List valid = validSensors(role)
    List<BigDecimal> values = metricValues(valid)
    return [
        active: valid.size(),
        total: sensors.size(),
        excluded: sensors.findAll { !valid.contains(it) }.collect { it.displayName },
        median: medianOf(humidityValues(valid)),
        metric: medianOf(values),
        peak: values ? values.max() : null
    ]
}

// ==================== Utilities ====================

private void sendNotification(String message) {
    if (notificationDevice) {
        notificationDevice.deviceNotification(message)
        logInfo("Notification sent: ${message}")
    } else {
        logWarn("No notification device configured. Message: ${message}")
    }
}

void logsOff() {
    checkVersion()
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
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
