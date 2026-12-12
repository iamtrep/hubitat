<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Fridge Monitor

Watches a refrigerator or freezer through its smart plug, and its door contacts if it has any: compressor starts that work or trip, runs, defrosts and the door. It sends its own alerts and keeps the figures that show a fridge aging.

## What it does

One instance watches one fridge. Each power reading falls in a band: idle, the level after an overload trip, the interior light, the compressor running, the defrost heater, or a start surge. The app follows the fridge from band to band, as a state machine:

- **A good start** is a run of readings in the running band that holds for 20 s. Short runs of a minute or two count: an old fridge's thermostat often stops the compressor that soon.
- **A failed start** is a surge (700 W and up by default) followed by the trip level within 30 s of the last surge reading. Readings in between do not end the attempt: a failed start can read 950 W, then 257 W, then 11 W. With no trip reading, the reading that stands when the 30 s pass decides: a surge still standing waits for the next report (the plug can report late), a run decides by whether it holds, and anything lower is a failed start. A start the plug's own relay cuts counts as failed too.
- **A defrost** is the heater's level held for 2 minutes; the next run is its recovery run.
- **The door** is open when a contact says open, or the light shows in power while the compressor is off. Either can fail alone (a contact with a dead battery, a burnt-out bulb), so either is enough, and each checks the other: `lightOk` goes false when a door is open 10 s with no light, `contactOk` when the light shows with every contact closed.

A light reading only stands until the plug's next report, and a plug that stops reporting leaves its last reading in place. So before raising *door ajar* on the light alone, the app asks the plug for a reading: the light seen again raises it, a lower reading drops it, and no answer raises *plug silent* instead. A light reading taken while a contact was open counts only from the moment the contacts close.

The state is published on a Fridge State device, which rules, dashboards and InfluxDB Logger can follow. Every night the day's figures go in a CSV in File Manager (`fridge-<app id>.csv`), and the last 35 days stay in the app for the 28-day figures.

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
| Notification devices, Send notifications | on | With notifications off, alerts still go on the device's `alert` attribute |
| Start surge from | 700 W | |
| Compressor running from | 100 W | Up to the defrost level |
| Defrost heater from | 450 W | Up to the surge level |
| Light from, up to | 25, 90 W | Only while the compressor is off |
| Trip level from, up to | 5, 20 W | Turn off when the fridge idles in that range |
| Door ajar after, repeat every | 3, 10 min | |
| Long run at least | 120 min | Raised to 1.5 × the longest daily 99th-percentile run of the last 28 days |
| Not cooling after | 180 min | No run, outside a defrost, with the relay on |
| Stalled after a trip | 20 min | No good start since a failed one |
| Failed starts in a row | 3 | |
| Defrost too long after | 15 min | |
| No defrost for | 36 h | Off by default |
| Plug silent | | No reading for 75 min (a plug reports at least hourly), or no answer to a refresh |

Each alert has its own switch. An alert sends one message when it is raised and one when it clears.

### Calibrating

The defaults are a 34-year-old fridge's: idle under 1.3 W, 11 W after an overload trip, light about 40 W, running 130–160 W, defrost about 550 W for 6–7 minutes every 22 h, surges of 900–980 W. Another fridge needs its own levels. A day of its plug's readings shows them; set each band's edges in the gaps between the levels it holds. Two cases from a second fridge:

- It reads 6–7 W for minutes after a door closes, inside the trip range, so its trip level is off.
- It holds 28 W and 57–59 W at times, which are not its light (about 40 W), so its light band is about 33–52 W. Its defrosts last 14–18 minutes, so its *defrost too long* is 25 minutes.

## The Fridge State device

| Attribute | Values |
|---|---|
| `fridgeState` | `off`, `idle`, `starting`, `running`, `defrost`, `tripped`, `stalled` |
| `door` | `open`, `closed` |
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

## Aging

The CSV row and the 28-day figures hold what changes as a fridge ages: the share of failed starts (with its 95 % interval), quick restarts (a compressor restarted less than 2 minutes after it stopped, before its pressures equalize, fails far more often), relay trips, duty cycle, run lengths, and defrost length and spacing.
