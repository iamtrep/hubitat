<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Fridge Monitor

Watches a refrigerator or freezer through its smart plug, plus door contacts and a temperature sensor if it has them: compressor starts that work or trip, runs, defrosts, the door, and whether it cools. It sends its own alerts and keeps the figures that show a fridge aging.

## What it does

One instance watches one fridge. Each power reading falls in a band: idle, the level after an overload trip, the interior light, the compressor running, the defrost heater, or a start surge. The app follows the fridge from band to band, as a state machine:

- **A good start** is a run of readings in the running band that holds for 20 s. Short runs of a minute or two count: an old fridge's thermostat often stops the compressor that soon.
- **A failed start** is a surge (700 W and up by default) followed by the trip level within 30 s of the last surge reading. Readings in between do not end the attempt: a failed start can read 950 W, then 257 W, then 11 W. With no trip reading, the reading that stands when the 30 s pass decides: a surge still standing waits for the next report (the plug can report late), a run decides by whether it holds, and anything lower is a failed start. A start the plug's own relay cuts counts as failed too.
- **A defrost** is the heater's level held for 2 minutes; the next run is its recovery run.
- **The door** is open when a contact says open, or the interior light shows in power. Either can fail alone (a contact with a dead battery, a burnt-out bulb), so either is enough, and each checks the other: `lightOk` goes false when a door is open 10 s with no light, `contactOk` when the light shows with every contact closed.

The light shows in three ways:

- **With the compressor off**, as a reading in the light band. A reading that comes straight from idle is the light at once. One that comes from a run needs to hold 20 s, because a compressor that stops passes through the light band for a few seconds.
- **With the compressor running**, as a rise of 30–50 W over the run level, once the run is 30 s past its start ramp. The light goes off on a drop of the same size, or once the reading is back near the level under it.
- **Across a start or a stop.** A compressor that stops with the light on leaves the light alone, so the door stays open. A start's ramp can't show the light, so a door open when the compressor starts stays open through the ramp. 75 s into the run, a reading 15 W or more above the fridge's own run level means the light is still on; otherwise the door closed at the start. The app learns the run level, as the 95th percentile of the reading standing 75 s into its last 30 runs with no light. Until it has 10 of them, a start ends the light. A light reading from idle less than 20 s before a start is the start's own ramp, not a door.

A light reading only stands until the plug's next report, and a plug that stops reporting leaves its last reading in place. So before raising *door ajar* on the light alone, the app asks the plug for a reading: the light seen again raises it, a lower reading drops it, and no answer raises *plug silent* instead. A light that comes on with a door contact (up to 3 s before it) belongs to that door: once the contacts close, it counts again only after it has held 20 s.

### Warm and not cooling

After a load of groceries, a compressor can run for hours while the fridge does what it should. With a temperature sensor in the fridge, the app tells that from a fridge that does not cool:

- A reading above the limit starts a warm episode. It ends 0.5 °C under the limit.
- The first 30 minutes are for warming up. From then on the temperature has to be at least 0.75 °C lower than 90 minutes before, or *warm and not cooling* is raised. So the first alert can come 2 hours after the limit is passed. Each side is an average over 15 minutes, because a sensor's readings jump by a few tenths.
- A defrost warms the fridge, so the 2 hours start again when it ends.

While the sensor reports, this alert takes the place of *long run*. The long-run alert is back when the sensor has been silent for 75 minutes, or when *warm and not cooling* is turned off. The sensor should report at least every 30 minutes; one that reports only on large changes can't feed this check.

The values come from one fridge: its slowest 90 minutes after a load was a fall of 1.07 °C, and it once stayed level for an hour while cooling well. The sensor reads air, not food, and the alert is not an early warning: use a plain temperature alert for that.

The state is published on a Fridge State device, which rules, dashboards and InfluxDB Logger can follow. Every night, at a time between 00:05 and 00:54 set by the app's id, the day's figures go in a CSV in File Manager (`fridge-<app id>.csv`), and the last 35 days stay in the app for the 28-day figures. Each row is filed under the day before the close. A close that was missed, with the hub off for example, runs after 01:00, and the next row is shorter, so a row can cover more or less than one day; its share of time running is over the time it covers.

## Install

1. Add `FridgeMonitor.groovy` in **Apps Code** and `FridgeMonitorState.groovy` in **Drivers Code**.
2. In **Apps**, choose **Add user app** and pick **Fridge Monitor**.
3. Pick the plug, the door contacts if any and the notification devices, check the power levels, then press **Done**.

Saving creates the Fridge State device. Its label follows the app's: an app named "Basement fridge" gets "Basement fridge State".

## Settings

| Setting | Default | Notes |
|---|---|---|
| Plug | | Any Power Meter. If it also has Switch, its relay is watched: a switch-off the hub did not command is a relay trip |
| Door contacts | | Optional, any number |
| Temperature sensor | | Optional, inside the fridge |
| Notification devices, Send notifications | on | With notifications off, alerts still go on the device's `alert` attribute |
| Start surge from | 700 W | |
| Compressor running from | 100 W | Up to the defrost level |
| Defrost heater from | 450 W | Up to the surge level |
| Light from, up to | 25, 90 W | The light alone, with the compressor off |
| The light during a run: a rise from, up to | 30, 50 W | The light's own draw, seen as a rise over the run level |
| Trip level from, up to | 5, 20 W | Turn off when the fridge idles in that range |
| Door ajar after, repeat every | 3, 10 min | |
| Long run at least | 120 min | Raised to 1.5 × the longest daily 99th-percentile run of the last 28 days. Held while a temperature sensor reports |
| Warm above | 6 °C (43 °F) | With a temperature sensor. Set it for a freezer |
| Not cooling after | 180 min | No run, outside a defrost, with the relay on |
| Stalled after a trip | 20 min | No good start since a failed one |
| Failed starts in a row | 3 | |
| Defrost too long after | 15 min | |
| No defrost for | 36 h | Off by default |
| Plug silent | | No reading for 75 min (a plug reports at least hourly), or no answer to a refresh. A plug without a refresh command is not asked: with the light showing for the door-ajar limit it raises this alert after the wait unless the plug reports on its own, so the light alone does not raise door ajar |

Each alert has its own switch. An alert sends one message when it is raised and one when it clears.

### Calibrating

The defaults are a 34-year-old fridge's: idle under 1.3 W, 11 W after an overload trip, light about 40 W, running 130–160 W, defrost about 550 W for 6–7 minutes every 22 h, surges of 900–980 W. Another fridge needs its own levels. A day of its plug's readings shows them; set each band's edges in the gaps between the levels it holds. Two cases from a second fridge:

- It reads 6–7 W for minutes after a door closes, inside the trip range, so its trip level is off.
- It holds 28 W and 57–59 W at times, which are not its light (about 40 W), so its light band is about 33–52 W. Its defrosts last 14–18 minutes, so its *defrost too long* is 25 minutes.

## The Fridge State device

| Attribute | Values |
|---|---|
| `fridgeState` | `off`, `idle`, `starting`, `running`, `defrost`, `tripped`, `stalled` |
| `door` | `open`, `closed`: a contact or the light |
| `lastRunMinutes`, `lastOffMinutes` | the last run's length; the time from the last stop to the last start attempt |
| `startAttempts24h`, `failedStarts24h` | over the last 24 h |
| `dutyCycle24h`, `dutyCycle7d` | % of the time running |
| `failedStartShare28d`, `quickRestartShare28d` | % of start attempts that failed, and that came less than 2 min after a stop |
| `relayTrips30d` | |
| `lastDefrost` | the end of the last defrost, epoch ms |
| `alert` | the active alerts, comma-separated, or `none` |
| `lightOk`, `contactOk` | with door contacts only |

The device has no commands.

## What is counted

The plug reports a change of 10 W or more, at most every 10 s, so the counts depend on what it reports. A failed start is seen by a surge reading or by the trip level; on a fridge with the trip level off, a failed start whose surge falls between reports is missed. The relay is seen only through the plug's switch reports.

A door opening counts once it ends: from its first contact or light reading to the last contact closing or the light going off. Openings during a run need a filter, because some compressors read about 40 W higher for a few seconds just before they stop. An opening seen only by the light during a run counts once the run has gone on 2 minutes past it, and not when the light ended with the run. Openings shorter than the plug's reporting can be missed.

Checked against a fridge's door contacts over three days (85 openings), the light alone found 39 of the 40 openings with the compressor off and 39 of the 45 during a run, missing only those of 8 s or less. None of the 68 openings it counted lacked a contact opening. On a fridge with no contacts, 7 of 213 counted openings over 10 weeks fell between midnight and 6:00.

## Aging

The CSV row also has the day's door openings, the minutes open, and how many were seen by the light alone. The CSV row and the 28-day figures hold what changes as a fridge ages: the share of failed starts (with its 95 % interval), quick restarts (a compressor restarted less than 2 minutes after it stopped, before its pressures equalize, fails far more often), relay trips, duty cycle, run lengths, and defrost length and spacing.
