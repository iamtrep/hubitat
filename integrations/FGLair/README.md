<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# FGLair (Fujitsu Mini-Split) Integration

Parent/child integration for Fujitsu mini-split heat pumps that authenticate against the FGLair cloud (hosted on Ayla Networks' IoT platform). The manager app handles sign-in, token refresh, and periodic property polling. Each indoor unit is exposed as a child device implementing the standard `Thermostat` capability plus a parallel custom surface for Fujitsu-specific modes and fan speeds.

> **Note:** This integration is in beta and is not affiliated with or endorsed by Fujitsu or Ayla Networks. Report problems with it on [GitHub](https://github.com/iamtrep/hubitat/issues), not to them.

## Requirements

- A Fujitsu mini-split with a Wi-Fi adapter that works in the FGLair app, and that account's email and password
- Hubitat firmware 2.5.0 or later, and internet access: everything goes through the FGLair cloud

What has and hasn't been tried is under [Known limits](#known-limits).

## Components

| Component | Type | Description |
|---|---|---|
| **FGLair Manager** | App | Ayla authentication, periodic poll, command dispatch, orphan tracking, property discovery debug section |
| **Fujitsu Mini-Split** | Driver | One device per indoor unit; mode, setpoints, fan speed, room temp, outdoor temp, fault and operational status, device metadata |

## Installation

1. Add the code, either way:
   - **Hubitat Package Manager:** the package isn't in the search list. Choose **Install**, then **From a URL**, and enter `https://raw.githubusercontent.com/hubitrep/hubitat/refs/heads/main/FGLair/packageManifest.json`
   - **By hand:** in **Drivers Code**, then in **Apps Code**, use **Import** with
     `https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/integrations/FGLair/FujitsuMiniSplit.groovy` and
     `https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/integrations/FGLair/FGLairManager.groovy`
2. In **Apps**, choose **Add User App**, then **FGLair Manager**.
3. Under **Settings**, check the **Region**, `us` by default.
4. Click **Login to FGLair** and enter your FGLair email and password.
5. The integration discovers indoor units within ~5 seconds and creates one child device per unit.

## Authentication

Email + password against Ayla's `/users/sign_in.json`. The access token (~24 h) is refreshed automatically 5 minutes before expiry. If the refresh token is rejected, the manager re-signs in using stored credentials. Network errors and 5xx responses are retried on the next poll. FGLair refuses valid logins for some minutes after too many of them, so a refused automatic sign-in is retried: after 2 minutes, then 4, 8, 16 and every 30. Meanwhile the units show offline, commands are reported as failed, and the manager page shows the error with a login link, needed only if the password changed. If FGLair keeps returning 401 on fresh tokens, the manager stops polling and shows the error on its page until you log in again. Commands issued while a token refresh is in progress are queued and sent once it completes; a command still queued after 2 minutes is dropped and reported as failed.

Region (US / EU) is configurable on the manager page; the region setting drives the base URL and the `app_id` / `app_secret` pair used for sign-in. Changing the region signs you out, since tokens from one region are rejected by the other; log in again afterwards.

## Devices

### Fujitsu Mini-Split

**Standard capability surface (canonical values only):**
- `thermostatMode` — `off`, `heat`, `cool`, `auto`. The unit's `dry` mode reports as `cool` (the compressor runs its cooling cycle) and `fan_only` as `off` (no compressor).
- `thermostatFanMode` — `auto`, or `on` when the unit runs a fixed fan speed
- `temperature` — room temperature from `display_temperature`, corrected by the sensor offset if one is set; under room control, the room sensors' reading
- `heatingSetpoint` / `coolingSetpoint` / `thermostatSetpoint`
- `thermostatOperatingState` — `idle` / `heating` / `cooling` / `fan only`. The cloud doesn't report whether the compressor is running, so this is estimated from room temperature and setpoint: heating starts once the room is 0.5°C below the setpoint and continues until it reaches it; cooling mirrors that above the setpoint. `dry` reports `idle`, and so does heating while the unit defrosts.

**Custom Fujitsu surface (full unit enum):**
- `fujitsuMode` — `off`, `heat`, `cool`, `auto`, `dry`, `fan_only`
- `fanSpeed` — `auto`, `quiet`, `low`, `medium`, `high`
- `outdoorTemperature` — temperature reported by the outdoor unit (number). It reads a few degrees above the weather in the cold.
- `errorCode` — raw Fujitsu error code (number; `0` = no fault). Transitions `0 → non-0` log a warning; `non-0 → 0` logs an info-level clear.
- `opStatus` — raw operational status (number). Logged at info level on change.
- `operationStatus` — `opStatus` in words: `normal`, `defrost`, or `unknown <number>`
- `healthStatus` — `online` / `offline`, from the unit's cloud connection status. Also set to `offline` after 5 consecutive failed cloud requests, after 5 consecutive failed property reads for that unit, when the unit has left the sensor wakes of three wake intervals unanswered (45 minutes by default), while FGLair refuses the login, or when the manager stops polling on an auth failure. The event description gives the reason.
- `unitTemperature` / `unitSetpoint` — the unit's own sensor reading and setpoint, before any offset or bias
- `controlBias` — the heat bias room control currently applies (°C)
- `commandStatus` — `ok` / `failed`, the outcome of the last write to the unit. Failed writes are not retried, since a retried write can jam the unit's cloud write queue; the next poll restores the real state.
- `setFujitsuMode(String)` command — accepts the full mode enum
- `setFanSpeed(String)` command — accepts the full fan-speed enum

The standard surface keeps dashboards, Rule Machine triggers, and Alexa/Google integrations working for the canonical 80% case. The custom surface gives full access to `dry`/`fan_only` modes and `quiet`/`low`/`medium`/`high` fan speeds for automations that need them.

Setpoint range: 16–30°C (heat), 18–30°C (cool), shifted by the sensor offset if one is set. Values outside the range are clamped with a warning logged. Setpoints are also **snapped to the nearest 0.5°C** before being sent to the unit — Fujitsu only accepts half-degree-Celsius increments, and a finer value will jam the Ayla cloud's datapoint queue.

**Device metadata** (visible on the device edit page's **Data** section, written via `device.updateDataValue`):
- `modelName` — e.g. `ASUG15LZTD : AP-WF1E`
- `firmwareVersion` — Fujitsu MCU firmware identifier
- `deviceName` — the WiFi adapter's identifier
- `commVersion` — Ayla communication protocol version

### Dual setpoint model

Fujitsu units have one physical setpoint (`adjust_temperature`), but the driver tracks heating and cooling setpoints independently:

- `setHeatingSetpoint(t)` always updates `heatingSetpoint` locally. Writes to the unit when mode is `heat`, `auto`, `dry`, or `off`.
- `setCoolingSetpoint(t)` always updates `coolingSetpoint` locally. Writes to the unit when mode is `cool`, `auto`, `dry`, or `off`.
- When mode transitions to `heat`, the stored `heatingSetpoint` is auto-pushed to the unit. Same for `cool`.
- A heating setpoint below 18°C is only valid in heat mode. If the unit isn't confirmed in heat yet (for example right after a switch from cool), the driver holds it and sends it once a poll shows the unit in heat. Switching to another mode cancels it; it is dropped after 10 minutes.
- `thermostatSetpoint` is the device-confirmed value — updated only on the next poll, mirroring the built-in Ecobee integration. `heatingSetpoint` / `coolingSetpoint` are user-intent presets and update immediately on the command.

### Sensor offsets

The unit regulates on a sensor inside the indoor unit, which can read several degrees warmer or cooler than the room. The **Heating: unit sensor offset** and **Cooling: unit sensor offset** preferences (−4.0 to +4.0°C in 0.5°C steps, default 0) say how much warmer the unit's sensor reads than the room. With an offset set, the device works in room temperature:

- `temperature` is the unit's reading minus the offset. The event description gives the unit's own reading.
- A setpoint is written to the unit plus the offset, and the unit's setpoint is reported minus it. With a +2.0°C heating offset, `setHeatingSetpoint(21)` sets the unit to 23.0°C.
- The setpoint bounds shift with it: a +2.0°C heating offset makes the heating range 14–28°C.
- Heat uses the heating offset, cool and dry the cooling offset. Auto, off and fan only keep the offset of the last heat or cool mode.
- Changing an offset while the unit is in that mode resends the setpoint, so the room setpoint stays where it was.

Offsets are in 0.5°C steps because the unit only accepts setpoints on that grid. The IR remote and the FGLair app still show the unit's own values.

### Room control (heat)

The manager can regulate a unit on room sensors instead of its own sensor. Turn it on per unit under **Room control (heat)** on the manager page and pick:

- **Room sensors**, combined as the median (default), the average or the coldest. A sensor with no activity for longer than the stale limit (default 120 min) is left out.
- **Outdoor sensor** (optional). The unit's own `outdoorTemperature` is biased by the compressor and the sun, so it isn't used.
- **Tuning** (optional): base bias, proportional, integral and outdoor gains.

Every 5 minutes the manager computes a bias: a PI term on the room error (target minus room), plus an outdoor term, added to the base bias. The child uses it in place of the heating offset, so the unit's setpoint is the room target plus the bias, and the room target keeps working as before for schedules, HomeKit and dashboards. Writes are on the unit's 0.5°C grid, at most one per 15 minutes and 1.0°C per change, and only when the computed bias has moved 0.35°C from the one in use.

- Off, cool, any other mode, or an offline unit freezes the controller.
- With every room sensor stale, the bias returns to the base bias.
- After a lowered target (a night setback) the integral is held until the room first reaches the new target, so the bias learned during the day survives the night.
- Turning room control off restores the fixed heating offset.

`temperature` shows the room sensors' reading while room control is on; `thermostatOperatingState` still compares the unit's reading with the setpoint written to it.

### Standard command policy

The standard Hubitat `Thermostat` and `Thermostat Fan Mode` capabilities define commands that exist regardless of the supported-mode list. The driver maps them as follows:

| Command | Behavior |
|---|---|
| `auto()` / `cool()` / `heat()` / `off()` | route to `setThermostatMode(...)` |
| `emergencyHeat()` | warn, route to `setThermostatMode("heat")` (no aux strip on mini-splits) |
| `fanAuto()` / `setThermostatFanMode("auto")` | `setFanSpeed("auto")` |
| `fanOn()` / `setThermostatFanMode("on")` | `setFanSpeed("high")` (closest to "continuous full fan") |
| `fanCirculate()` / `setThermostatFanMode("circulate")` | warn, route to `setFanSpeed("low")` (closest to "gentle circulation") |

### Optimistic updates

The `optimisticUpdates` driver preference (default **on**) controls how non-setpoint attributes behave on write:

- **On** — `thermostatMode`, `fujitsuMode`, `thermostatOperatingState`, `thermostatFanMode`, and `fanSpeed` flip immediately on the command, before the cloud or unit confirms.
- **Off** — these attributes wait for the next poll cycle (truthful device state).

`heatingSetpoint` / `coolingSetpoint` always update immediately on command (user intent, not device state). `thermostatSetpoint` always waits for poll confirmation.

For 30 s after a mode, fan speed or setpoint write, a poll that still reports the old value is ignored, so a poll that lands before the write reaches the cloud doesn't flip the attributes back. A poll that reports the written value, or a failed write, ends the window early.

## Polling

Default poll interval is 60 s. Configurable to 30 / 60 / 120 / 300 s. Each cycle fetches the device list, then issues one plain `properties.json` GET per indoor unit, at most 4 at a time — mirroring `ayla-iot-unofficial`'s `device.async_update()`. Mode, setpoint and fan changes propagate to the cloud within seconds.

Room and outdoor temperatures are "sensed" properties: the cloud serves a cached value it refreshes on its own only about once a day. The manager wakes each unit's sensors by writing `refresh=1` once per **Wake sensed temps every** interval (10 / 15 / 30 / 60 min, default 15), independent of the poll interval; a later poll reads the fresh values. Writing it more often risks jamming the unit's cloud write queue, which blocks setpoint changes from every source.

The cloud stamps each property with the time the unit last posted it. A poll that finds a newer time for a property sends its attributes even when the value is unchanged, so the device's last activity shows when the unit last reported. A poll that finds the same time repeats what the cloud already held, and only a changed value goes out. After a hub reboot or a code update the first poll sends every attribute.

The device's **Refresh** command wakes the sensors and reads 15 s later. Wakes are limited to one per minute per unit; a refresh inside that window only reads.

The cloud reports 65535 for a value the unit doesn't have; the attribute then keeps its last value. An outdoor reading of 0 means the unit doesn't measure it, and is ignored.

## Orphans

If a unit is removed from your FGLair account, the Hubitat child is flagged as orphaned on the manager page but **not auto-deleted**. Click **Remove orphaned devices** on the manager and confirm to remove them.

## Removal

Removing the **FGLair Manager** app also deletes its units' devices, the stored login and tokens. Nothing changes in the FGLair account or on the units, which keep their last settings. If room control was on, a unit stays at the setpoint it was last given, which can differ from the room target.

## Known limits

- It has run on one indoor unit, an ASUG15LZTD with an AP-WF1E Wi-Fi adapter, on a US-region account. Other models may report other properties.
- The EU region and accounts with several units are untested.
- Not yet seen on a real unit: `dry` and `fan_only` modes, a defrost, a refused login and its retries, a unit that stops answering.
- The unit's compressor state isn't reported, so `thermostatOperatingState` is an estimate.
- The room temperature scale was checked against the outdoor sensor only. If `temperature` looks off, compare `unitTemperature` with a thermometer beside the indoor unit.
- Louver swing, economy, powerful, minimum heat and outdoor quiet modes are not supported.

## Discovered Properties (debug)

A **Discovered properties (debug)** link on the manager's main page opens a page listing every Ayla property name observed across polls, with each property's last-seen value. This is a development aid for adding coverage of properties the integration doesn't expose yet — different Fujitsu models report different property sets, and the discovery section makes the unit's actual property surface visible without dumping logs. A **Reset discovered properties** button clears the accumulator if you want a fresh snapshot.

## Acknowledgments

Protocol facts (endpoints, body shapes, integer codes) lifted from:

- **[ayla-iot-unofficial](https://github.com/rewardone/ayla-iot-unofficial)** (MIT) — Python reference for the Ayla IoT platform and Fujitsu FGLair.
- **[Home Assistant `fujitsu_fglair` component](https://github.com/home-assistant/core/tree/dev/homeassistant/components/fujitsu_fglair)** (Apache 2.0) — for capability mapping inspiration.

- **[fglair_for_homeassistant](https://github.com/bigmoby/fglair_for_homeassistant)** and **[pyfujitsugeneral](https://github.com/bigmoby/pyfujitsugeneral)** — the defrost status value, the login lockout and the unit's own report times.

This integration is an independent reimplementation; no source from these projects is incorporated.

## License

MIT — see individual source files for the full license text.
