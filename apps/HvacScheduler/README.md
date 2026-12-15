<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# HVAC Scheduler

A thermostat scheduler for Hubitat Elevation with named profiles, several schedules per zone, holds, mode overrides, occupancy, an eco offset and pause handling. Each program publishes what it is doing on its own program device, so rules, dashboards, Maker API and other apps can read and control it. The parent app also serves a small HTTP API.

It covers what the built-in Thermostat Scheduler does and fixes four of its known problems: the eco offset stacking when changed while on, eco off resuming the time schedule during Away, Away not being restorable after a manual change, and Rule Machine reaching only one scheduler per thermostat.

## Files

| File | Type | Name on the hub |
|---|---|---|
| `HvacScheduler.groovy` | App (parent) | HVAC Scheduler |
| `HvacSchedulerProgram.groovy` | App (child) | HVAC Scheduler Program |
| `HvacSchedulerProgramDevice.groovy` | Driver | HVAC Scheduler Program Device |

## Install

1. Add the two apps in **Apps Code** and the driver in **Drivers Code**.
2. In **Apps**, choose **Add user app** and pick **HVAC Scheduler**. The parent enables OAuth for itself on install.
3. Open the parent and choose **Create New Program**. Pick the thermostats, name the program and press **Done**.

A program controls one or more thermostats that share a schedule, usually one zone. Saving it creates the program device **"<program> scheduler"** (for example "Living room scheduler"). The device belongs to the program and is deleted with it.

## Programs

The program's main page shows what is in effect and why, the next period, the thermostats (a setpoint the thermostat's mode doesn't use is dimmed), and the week of the active schedule as a timeline. Its controls are the **Running** and **Eco** switches, **Apply now**, a hold (profile, until, **Hold**), and **Skip to** the next period or **Resume schedule**. Four pages hold the setup: **Schedule**, **Comfort** (the profiles), **When it changes** (mode overrides, occupancy and pause conditions) and **Thermostats and advanced**.

Clicking a period, profile or override opens its editor in place of the list, with **Save** and **Cancel**. Settings on *When it changes* and *Thermostats and advanced*, and a schedule's switches, apply as soon as they change, without **Done**.

A new program starts with the profiles Home, Sleep and Away, one schedule, Normal, with Wake at 06:30 (Home) and Night at 22:00 (Sleep) every day, and an override from the Away mode to the Away profile.

### Profiles

A profile is a named set of values: heating setpoint, cooling setpoint, fan mode and thermostat mode. Each value is optional; a blank value leaves the thermostat as it is. Setpoints can come from number hub variables. The program marks the hub variables it uses as in use, applies a change to one at once, and follows a rename. Schedules, mode overrides and holds use profiles by name, so editing a profile changes every place that uses it. Renaming a profile updates those references. A profile in use cannot be deleted; the page lists where it is used.

Setpoints use the hub's temperature scale. Valid values are 0 to 40 °C or 32 to 104 °F.

### Schedules

A program can have several schedules, for example Normal and Vacation. The active schedule is the one running now; the default schedule is the one used when no switch asks for another. **Make *X* the default schedule** on the *Schedule* page and the `setSchedule` command change the default.

Every schedule has two optional switch lists, **Use this schedule while any of these is on** and **Use this schedule while any of these is off**, for example a peak-day schedule selected by a switch. The active schedule is the first schedule in the list whose switches ask for it; when none does, it is the default schedule. **Move up** and **Move down** set the order. A change of active schedule applies like a period transition, and the main page says which switch made a schedule active. Renaming a schedule keeps its switches; a copy starts without them. The default schedule cannot be deleted; a schedule active because of a switch can, and the program falls back.

Each schedule is one of two types:

- **Time of day:** day groups, each with its own periods. Every day belongs to exactly one group. A period starts at a fixed time, at sunrise or sunset with an offset in minutes, or at the time held in a DateTime hub variable, and uses a profile or its own custom setpoints. Before the first period of a day, the previous day's last period is in effect. On the *Schedule* page each group shows the seven days as buttons: clicking a day moves it into that group, and clicking a day the group already has gives it a group of its own with a copy of its periods.
- **Hub mode:** rows that map one or more hub modes to a profile or custom setpoints. A mode with no row leaves the thermostats as they are. Modes are matched by id, so renaming a mode keeps its row.

### Mode overrides

An override maps a hub mode to a profile and applies on top of any schedule while the hub is in that mode. A new program maps the hub mode named Away, when there is one, to the Away profile, which reproduces the built-in Away row. Modes are matched by id, so renaming the mode keeps the override.

### Eco offset

Eco lowers the heating setpoint and raises the cooling setpoint by the offset (default 2.0 °C or °F, in the hub's scale). It is applied to whatever the schedule, override or hold resolves to and is never stored as a setpoint, so changing the offset while eco is on recalculates from the schedule. By default eco also applies on top of mode overrides; the **Also apply eco on top of mode overrides** option turns that off.

Eco can also follow switches: **Eco while any of these is on** and **Eco while any of these is off** (a peak-event switch, for example). Eco is on while the **Eco** switch on the main page is on or any of these switches calls for it. The two are independent: turning the **Eco** switch off leaves the switches' eco in place, and a switch clearing leaves an eco turned on by hand or by `setEco`.

### Occupancy

A program can take one motion sensor as its occupancy sensor, on the *When it changes* page. The zone counts as occupied once the sensor has been active for **Occupied after** minutes (default 5) and as vacant once it has been inactive for **Vacant after** minutes (default 30). To use several sensors, or presence sensors, combine them first with Zone Motion Controller or Sensor Aggregator and pick that device.

**While occupied, use profile** names the profile people want when they are there, for example *Present* at 20 °C. Each time period and each hub-mode row has a **Use the occupied profile while occupied** option. While the zone is occupied, a period with that option on takes the occupied profile's heating setpoint when it is higher than its own, and its cooling setpoint when it is lower. Fan and thermostat modes stay the period's. The period's own values apply when the zone is vacant, so a program whose sensor stops reporting keeps to its schedule.

Occupancy applies to the schedule only: holds, mode overrides (Away, for example) and pauses take precedence. An occupancy change never ends a hold. Eco applies on top of the occupied profile.

### Holds

A hold replaces the scheduled values until it ends. It holds a profile or explicit setpoints, with one of four ends:

| End | Meaning |
|---|---|
| `next` | Until the next schedule transition or change of active schedule, or until a mode override starts or ends |
| minutes | For that many minutes (1 to 999999) |
| ISO time | Until a date and time, for example `2026-10-03T22:00:00-04:00` |
| `indefinite` | Until resumed |

**Advance** starts a `next` hold on the next period's values. **Resume** (or **End hold**) clears the hold and writes the whole target again. Holds with a time or no end stay in force through mode changes.

### Precedence

The program resolves one target from these layers, highest first, and applies the eco offset last: paused or restricted, hold, mode override, active schedule (the first schedule a switch asks for, else the default schedule, with the occupied profile in periods that use it while the zone is occupied). Turning one layer off re-resolves the rest, so nothing stale is left behind.

### Writing to thermostats

- Only values that differ from the thermostat's current attributes are written. In heat or cool mode only that setpoint is written; in auto mode the required heat/cool separation (default 2.0 °C or °F, in the hub's scale) is enforced. A thermostat that is off gets no setpoints.
- **Apply now** writes the whole target even when nothing differs.
- A thermostat mode changed by someone else (a rule, another app, a person) triggers an apply for that thermostat, so the matching setpoint is written at once.
- A setpoint changed at the thermostat stays until the program's next write. Meanwhile `status` is `manual`.
- With **Check each write** on (default), the program reads the attributes back 30 seconds after a write and sets `lastApply` to `ok`, `partial` or `failed`, with a warning in the log for writes that did not take. It never resends; resending is Hubitat's Command Retry, a per-device platform setting.
- After a hub restart the program re-applies the schedule; **Apply the schedule after a hub restart** turns that off.

### Pause and restrictions

The program device's switch is the program's own on/off: off pauses it. Optional restrictions pause it too: any of a list of switches being on, any of another list being off (a peak-event switch and an HVAC Interlock status device can pause the same program), a time window (fixed times or sunrise/sunset with offsets in minutes), days of the week, and hub modes. Settings choose what happens:

- **While paused:** leave the thermostats as they are, or turn them off.
- **When the pause ends:** restore the recorded thermostat mode and apply the schedule (default), or leave the thermostats off.

## Importing from Thermostat Scheduler

The parent's **Import from Thermostat Scheduler** page lists the built-in Thermostat Schedulers on the hub. **Import** creates a program from one and leaves the built-in scheduler as it is.

What is imported: the thermostats, the periods with their start times (fixed, sunrise or sunset with an offset, or a hub variable), the day groups, the heating and cooling setpoints (hub variables included), fan and thermostat modes, a Hub Modes schedule, for a time-period scheduler the Away values as an **Away** profile with an override on the Away mode (a Hub Modes scheduler ignores them, and its Away row, if any, imports as an ordinary row), the EcoMode offset, the required separation, *Set thermostats upon hub startup*, and the restrictions: the switch and its polarity, *Turn thermostats off when restricted*, the time window, the days and the modes. Periods and modes with the same values share one profile, named after all of them ("Wake / Return"). Eco is not applied on top of overrides, as in the built-in scheduler.

What is not imported, each reported as a warning on the new program's page: EcoMode used for Away, a hold in effect, a time window with only one end set, a restriction mode that no longer exists, and a period with no start time (a lone one is imported as starting at 00:00).

The new program starts paused and does not touch the thermostats. Open it, check it, press **Done**, disable the built-in scheduler, then turn the program on (its program device switch, or **Resume**).

## Program device

Driver **HVAC Scheduler Program Device**, capabilities Switch, Actuator and Refresh. It does not declare Thermostat, so it stays out of thermostat pickers. Attributes with nothing to report read `none`.

The device is how rules, Maker API, dashboards and other apps reach one program; the program app does the scheduling. A driver alone could not: it can't select the thermostats, subscribe to their events, read hub variables, serve the HTTP API or show the editor pages.

| Attribute | Values |
|---|---|
| `switch` | `on` running, `off` paused |
| `status` | `schedule`, `mode`, `hold`, `manual`, `paused`, `restricted` |
| `schedule` | Active schedule name: the schedule running now |
| `profile` | Profile in effect, `custom` for explicit setpoints, or `none`. The occupied profile while it raises the heating or lowers the cooling setpoint |
| `heatingTarget`, `coolingTarget` | Resolved setpoints in °C or °F (hub's scale), eco offset included. When no target applies to one of them, it keeps its last value; `status` and `profile` show when no target applies |
| `holdEnd` | `next`, `indefinite`, an ISO time, or `none` |
| `nextTransition` | ISO time of the next period, or `none` |
| `nextProfile` | Profile of the next period, or `none` |
| `eco` | `on` while eco is set by `setEco` (or the **Eco** switch) or by an eco list switch, otherwise `off` |
| `ecoOffset` | Offset in °C or °F (hub's scale) |
| `lastApply` | `ok`, `partial`, `failed` |
| `occupancy` | `occupied`, `vacant`, or `none` without an occupancy sensor |

| Command | Arguments |
|---|---|
| `on`, `off` | Run, pause |
| `resume` | Clear the hold and apply |
| `applyNow` | Write the whole target now |
| `advance` | Apply the next period's values now, as a `next` hold (time schedules only) |
| `holdProfile` | profile, end (`next`, `indefinite`, minutes or ISO time; blank means `next`) |
| `holdSetpoints` | heating, cooling (at least one), end |
| `setSchedule` | Schedule name: sets the default schedule; a schedule a switch asks for still runs first |
| `setEco` | `on` or `off` |
| `setEcoOffset` | Number from -10 to 10 |
| `refresh` | Re-publish the status |

Through Maker API, a command with several arguments takes them comma-joined in one path segment: `/devices/<id>/holdProfile/Sleep,next`.

## HTTP API

The parent app serves the API with one OAuth token for all programs. The **API and access** page shows the base URL and token, and has **Reset access token**, which asks for a confirmation first: every client using the old token stops working. Requests from the local network are allowed by default; requests through the Hubitat cloud are refused until **Allow requests through the Hubitat cloud** is on.

| Route | Purpose |
|---|---|
| `GET /programs` | Every program with its status; a disabled program is listed with `status` `disabled` only |
| `GET /programs/{id}` | Configuration, thermostats and status, with a `revision` |
| `PUT /programs/{id}` | Replace the configuration |
| `POST /programs/{id}/command` | Any program device command, as JSON |
| `POST /import` | Create a paused program from a built-in scheduler: `{"from": <app id>, "label": "<optional name>"}`; replies 201 with `id`, `name` and `warnings` |

Example, holding Sleep until the next transition:

```bash
curl -s -X POST -H 'Content-Type: application/json' \
  -d '{"command":"holdProfile","profile":"Sleep","end":"next"}' \
  "http://192.0.2.10/apps/api/<parent-app-id>/programs/<program-id>/command?access_token=<token>"
```

The reply carries the new status:

```json
{"ok": true, "id": 12, "name": "Living room", "switch": "on", "status": "hold", "schedule": "Normal", "defaultSchedule": "Normal",
 "profile": "Sleep", "heatingTarget": 18.0, "coolingTarget": 26.0, "holdEnd": "next",
 "nextTransition": "2026-10-04T06:30:00-04:00", "nextProfile": "Home", "eco": "off", "ecoOffset": 2.0, "lastApply": "ok"}
```

`schedule` is the schedule running now and `defaultSchedule` the default schedule. In the configuration, `active` names the default schedule; the key is the one earlier versions used, so existing clients keep working. Each schedule carries an `id`, which keeps its switch lists across a rename; the switch lists themselves are program settings and are not part of the configuration.

`PUT` takes `{"revision": <from GET>, "config": {...}}`, where `config` has the shape `GET` returns. Profiles, schedules, the default schedule (`active`) and overrides are required and replace the program's, with `occupancy` (`{"profile": "<name>"}`) optional; periods and rows may carry `"useOccupied": true`; `eco`, `options` and `restrictions` are optional and, when present, replace those settings. A configuration changed since the `GET` answers 409 with the current `revision`; a configuration that does not validate answers 400 with an `errors` list. A hold on a profile the new configuration drops ends. A schedule sent without an `id` takes the id, and so the switches, of the current schedule with the same name, or a new id; the switches of a schedule the configuration drops are removed.

Errors carry an `error` field: 400 for a body that is not a JSON object or a bad command or argument, 403 when local or cloud access is off, 404 for an unknown program, 409 for a disabled one. A malformed JSON body sent as `application/json` gets an empty 200 from the platform before the app runs.

While the parent's debug logging is on, `POST /programs` with `{"label": "<name>"}` creates a program (201) or returns the existing one with that label (200). Test tooling uses it; with debug logging off the route answers 404.

## Tests

Run from the repository root. On-hub tests target the default hub in `.hubitat.json` (an `@hubname` argument picks another). The slow ones are listed with `RUN_SLOW_TESTS=1`. Phases and known gaps are in `tests/TEST_PLAN.md`.

| Test | What it covers |
|---|---|
| `java -cp groovy-all-2.4.21.jar groovy.ui.GroovyMain apps/HvacScheduler/tests/test_core.groovy` | Core unit tests, off the hub |
| `RUN_SLOW_TESTS=1 bash apps/HvacScheduler/tests/test-tsp.sh` | Behavior on virtual thermostats with a test clock |
| `RUN_SLOW_TESTS=1 bash apps/HvacScheduler/tests/test-tsp-retry.sh` | Write check, with the Stubborn Thermostat test driver |
| `bash apps/HvacScheduler/tests/test-tsp-api.sh` | HTTP API, on the program `test-tsp.sh` provisions |
| `bash apps/HvacScheduler/tests/test-tsp-import.sh` | Importing the built-in scheduler the parity test uses |
| `bash apps/HvacScheduler/tests/test-tsp-interlock.sh` | Hub variable setpoints, eco by device command and by eco lists, pausing on an HVAC Interlock group, a schedule selected by a switch |
| `RUN_SLOW_TESTS=1 bash apps/HvacScheduler/tests/test-tsp-occupancy.sh` | Occupancy: both delays, the occupied profile, eco, holds, pauses |
| `RUN_SLOW_TESTS=1 bash apps/HvacScheduler/tests/test-tsp-parity.sh` | Side by side with a built-in Thermostat Scheduler |

## More

- [Built-in Thermostat Scheduler storage](BUILTIN-STORAGE.md): where the built-in keeps its configuration, as the importer reads it
- [Test plan](tests/TEST_PLAN.md)
- [Apps](../README.md)
