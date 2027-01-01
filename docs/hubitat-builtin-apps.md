<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hubitat built-in apps

What Hubitat's built-in apps and integrations do, where their documentation leaves it out, as code that uses or replaces them needs to know. What Groovy code on the hub can do in general is in [platform notes](hubitat-platform-notes.md); Maker API's HTTP surface is in [internal APIs](hubitat-internal-apis-apps.md#maker-api-specifics).

Every fact carries an evidence mark ([EVIDENCE.md](EVIDENCE.md)).

**Sections**

- [Built-in app names](#built-in-app-names)
- [Amazon Echo Skill](#amazon-echo-skill)
- [Climate Scheduler](#climate-scheduler)
- [Google Home](#google-home)
- [Google TV Integration](#google-tv-integration)
- [IPP Printer Integration](#ipp-printer-integration)
- [Power and Energy Manager](#power-and-energy-manager)
- [Rule Machine](#rule-machine)
- [Samsung TV Integration](#samsung-tv-integration)
- [Thermostat Scheduler](#thermostat-scheduler)

## Built-in app names

- **Match built-in apps by app-type id, not by name: names change, and community apps can share them.** Firmware 2.4.2.128 swapped the HomeKit app names and 2.4.2.129 reverted the swap *(staff: [gopher.ny 2.4.2.128](https://community.hubitat.com/t/154531/4), [gopher.ny 2.4.2.129](https://community.hubitat.com/t/154531/5))*.
  - On 2.5.2.129 "HomeKit Bridge" exposes hub devices to Apple Home and "HomeKit Controller Integration" controls HomeKit accessories from the hub *(probed 2.5.2.129, `/hub2/appsList`)*.
  - Shelly, UniFi Network (2.4.3.122) and MQTT (2.4.4.151) became built-in apps that can coexist with community apps of the same name *(staff: [gopher.ny 2.4.3.122](https://community.hubitat.com/t/157204/1), [gopher.ny 2.4.4.151](https://community.hubitat.com/t/161597/8))*.
- HomeKit Controller Integration runs only on a C-8 Pro. It arrived in 2.4.2.119 marked "requires C8 pro hub" *(staff: [gopher.ny 2.4.2.119](https://community.hubitat.com/t/154531/1))*. Installing it on a C-7 shows "Incompatible: This integration works only with hub revisions C8 Pro and newer." *(probed 2.5.2.139, C-7)*

## Amazon Echo Skill

- **Device names.** The native Amazon Echo Skill sends the device's label to Alexa as its name and the driver's name (the device Type) as its description; the device's name field is not used. Changing the label and running discovery again updated the Alexa name, and switching the device's driver and running discovery again updated the description *(probed firmware not recorded, throwaway virtual device)*.
- **Names after rediscovery.** A name edited in the Alexa app is not overwritten by rediscovery; forget the device in Alexa and discover it again to take the hub's label. The description can't be edited on the Alexa side, so it always follows the driver name, and devices on drivers with the same name get the same description *(community: [145974](https://community.hubitat.com/t/145974), [164196](https://community.hubitat.com/t/164196), [165275](https://community.hubitat.com/t/165275))*.
  - The Alexa app's detail page can show a stale value until it is reopened, and Alexa handles `[]` in a device name badly.

## Climate Scheduler

A built-in app, new in 2.5.3, that schedules thermostat setpoints, enforces temperature limits and runs booster fans *(docs: [2.5.3 release notes](https://community.hubitat.com/t/167413))*. Its app type is `Climate scheduler`, menu Automations, "Schedules, thermostats, booster fans, and temperature limits." *(probed 2.5.3.107–2.5.3.124, C-8 Pro, test instance with virtual devices)*. Its JSON API is in [internal APIs](hubitat-internal-apis-apps.md#climate-scheduler-json-api). It overrides manual changes, so code that also drives its thermostats or fans will fight it.

- **Device use.** Thermostats and fan switches in its document list the app in `appsUsing` *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*. Its `settings` were empty *(probed 2.5.3.107, C-8 Pro; false 2.5.3.124)*; they now hold `devicesPicked`, a map of device id to label *(probed 2.5.3.124, C-8 Pro)*. The document was not in app `state` *(probed 2.5.3.107, C-8 Pro; false 2.5.3.124)*; it now is, as a `configJson` string, with `revision`, `ceilingFanPrevious` and the status keys *(probed 2.5.3.124, C-8 Pro)*.
- **A save takes effect at once**: the thermostat got mode `heat` and the current period's setpoint within 1 s of the save *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*.
  - A period change ran at its minute *(probed 2.5.3.107, C-8 Pro)*.
  - Every save rewrote the current period's setpoint, undoing a manual change inside the limits *(probed 2.5.3.107, C-8 Pro; false 2.5.3.124)*;
  - now a save that changes the limits or the schedule temperatures rewrites it, and one that changes nothing, an area name or `limits.log` does not *(probed 2.5.3.124, C-8 Pro)*.
  - A save with `season: "off"` set the thermostat's mode to `off` *(probed 2.5.3.124, C-8 Pro)*.
- **Limits.** With limits on, a manual setpoint above `heatMax` was set back to `heatMax` within 100 ms, logged at info as `Climate scheduler corrected thermostat <deviceId>` when `log` is on. With `outside: "schedule"` it went to the period's setpoint instead (23 with `heatMax` 22 became the scheduled 21.5). A manual setpoint inside the limits was kept, and no hold appeared in `status.holds`. With limits off, a manual setpoint was kept *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*.
- **Mode.** With `season: "heat"`, a thermostat set to `off` by hand went back to `heat` within 40 ms, with no log line. A Virtual Thermostat's operating state set to `pending cool` or `cooling` was followed within 0.1 s by mode `heat` and `heating`, so cooling demand stays untested *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*.
- **Booster fans** are switches that turn on `start` minutes after a thermostat in the area starts heating or cooling ("Start delay (minutes)", 0 to 120 in 0.5 steps, default 1) and stay on `stop` minutes after demand ends (default 7) *(source: vue-hub2-climate-scheduler.min.js, 2.5.3.107–2.5.3.124)*.
  - With `start` 0 the fan turned on within 1 s of `heating` (30 ms on 2.5.3.124). Stops come on a once-a-minute pass, at second 0: with `stop` 1, the fan went off 62 to 79 s after `idle`; with `stop` 2 after 138 s and with `stop` 5 after 343 s *(probed 2.5.3.107, C-8 Pro; probed 2.5.3.124 for `stop` 1)*.
  - `status.fans.<groupId>` shows `wanted`, `running` and `since` *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*.
- **The app owns the fan switch.** Switched off by hand during demand, it was turned on again; switched on with no demand, turned off again. On 2.5.3.107 that took 5.5 and 9.8 s; on 2.5.3.124 it waited for the next minute pass (58 and 17 s) *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*. A fan can't be left on by hand outside demand.
- **Only `heating` and `cooling` count.** `pending heat` and `fan only` did not start the fan, nor did heating with `heat: false` on the group or with the app's `season` `off` *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*. With two thermostats, the stop delay began when the last one went `idle` *(probed 2.5.3.107, C-8 Pro)*. A save during demand left a running fan on, a hub reboot during a 5-minute stop delay kept the delay, and a switch outside every fan group was left alone *(probed 2.5.3.107, C-8 Pro)*.
- **Deleting the app** leaves its thermostats in their last mode and setpoint and its fan switches as they were *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*. Not tested: the 2-hour hold, `recheck`, the weekday/weekend split, the `cool` and `auto` seasons, several areas, a thermostat that does not confirm, a fan `start` above 0, cooling demand, ceiling fan groups, and a fan that is a dimmer or fan controller.

## Google Home

The built-in Google Home integration shares hub devices with Google Home. Linking Hubitat from the Google Home phone app (Works with Google) installs the app on the hub, which logs `installed...` *(probed 2.5.3.124, C-8 Pro)*. Google's API carries temperatures in degrees Celsius and accepts a setpoint command with up to one decimal place *(spec: [Google TemperatureSetting trait](https://developers.home.google.com/cloud-to-cloud/traits/temperaturesetting))*.

- **The built-in Virtual Thermostat is accepted.** A new Virtual Thermostat and one an app was driving both appeared in Google Home, showing mode `heat` and their setpoint. Adding a device to the app's device list and saving logged `updated...` and the device appeared without a re-sync *(probed 2.5.3.124, C-8 Pro)*. This contradicts a [forum report](https://community.hubitat.com/t/167286) that it doesn't appear.
- **Setpoint changes from Google reach the device in heat mode.** A change to 22.5 from the Google Home app's dial set `heatingSetpoint` and `thermostatSetpoint` to 22.5 °C about a second later, and the mode stayed `heat` *(probed 2.5.3.124, C-8 Pro, hub scale °C)*.
- **The app's debug log shows each report.** With "Enable debug logging" on, the app logs every report it sends as `postReportState payload:[devices:[states:[<deviceId>:[online:true, thermostatTemperatureSetpoint:21.8, thermostatTemperatureSetpointHigh:25, thermostatTemperatureSetpointLow:21.8, thermostatTemperatureAmbient:22.8, thermostatMode:heat], ...]]]`, all shared devices in one report *(probed 2.5.3.124–2.5.3.130, C-8 Pro)*.
- **The integration rounds up to one decimal.** Setpoints and temperatures are sent rounded toward +∞ to one decimal place: 21.01 is sent as 21.1, 21.73 as 21.8, 18.99 as 19.0, -5.55 as -5.5 and -0.05 as 0.0; whole numbers are sent as they are. Every value from 21.00 to 21.99 and 18.00 to 18.99 in 0.01 steps followed this *(probed 2.5.3.124–2.5.3.130, C-8 Pro, Virtual Thermostat, 222 values)*.
- **On a hub set to °F, values are converted to °C and then rounded up.** 70.71 °F (21.506 °C) is sent as 21.6, 0 °F as -17.7 and 69 °F as 20.6, for 143 values including 70.00 to 70.99 °F in 0.01 steps *(probed 2.5.3.130, C-8 Pro, Virtual Thermostat)*. A reading from 70.35 to 70.49 °F is therefore sent as a value at or above 70.5 °F, which a display rounding to whole °F would show as 71; Google's °F display was not observed *(inferred: the conversion above)*. Whole and half °F setpoints from 65 to 75 come back to the same whole degree *(probed 2.5.3.130, C-8 Pro)*.
- **A device Google hasn't synced yet is refused.** Reports for a device added to the app moments before were answered with HTTP 404, and the app logged `reportStateResponse Error: {"error": {"code": 404, "message": "Device ID cannot be found. This is usually an indication that the device may have been removed. Send a Request Sync to re-sync the device in Google.", "status": "NOT_FOUND"}}, giving up for now.` once per report; the errors stopped once Google had synced the device *(probed 2.5.3.130, C-8 Pro)*.
- **The Google Home app shows half degrees.** On a hub set to °C, the phone app showed what it was sent to the nearest 0.5 °C, so a value can show up to 0.3 °C off, more often above the real value than below *(probed 2.5.3.124, C-8 Pro)*:

| On the hub | Sent | Google Home app shows |
|---|---|---|
| setpoint 21.2, 21.3, 21.5 | 21.2, 21.3, 21.5 | 21, 21.5, 21.5 |
| setpoint 21.71, 21.73 | 21.8, 21.8 | 22, 22 |
| temperature 19.1, 19.37, 22.3, 22.72 | 19.1, 19.4, 22.3, 22.8 | 19, 19.5, 22.5, 23 |

The table is the probe above *(probed 2.5.3.124, C-8 Pro, Virtual Thermostat)*. The rounded value never comes back: the device kept 21.73 while Google showed 22 *(probed 2.5.3.124, C-8 Pro)*.

- **Modes.** The app tells Google a thermostat supports `off`, `heat`, `cool` and `heatcool`, in unit `C` on a °C hub. `auto` is sent as `heatcool` and `emergency heat` as `heat`. `thermostatTemperatureSetpointLow` and `High` are the heating and cooling setpoints *(probed 2.5.3.130, C-8 Pro, Virtual Thermostat)*.
  - `thermostatTemperatureSetpoint` was the heating setpoint in `heat` and the cooling setpoint in `cool`, `heatcool` and `off`. In `emergency heat` entered after `cool`, it was the cooling setpoint, so Google got mode `heat` with the cooling setpoint.
  - Not tested: `emergency heat` entered from `heat`, how the Google Home app displays values from a °F hub, mode changes from Google, setpoints sent by voice, sharing from a device's Assistants tab, and a component child device.

## Google TV Integration

A built-in app, new in 2.5.3, that pairs with an Android TV or Google TV over the Android TV Remote v2 protocol *(docs: [2.5.3 release notes](https://community.hubitat.com/t/167413))*. The protocol is in the [device reference](hubitat-device-reference.md#android-tv--google-tv-remote-protocol-v2). Tested against a mock TV only.

- **The device** has Switch, Refresh and NetworkDevice *(probed 2.5.3.111–2.5.3.124, C-8 Pro, mock)*,
  - plus Actuator *(probed 2.5.3.124, C-8 Pro)*.
  - Commands: `launchApp`, `sendRemoteCommand`, `setKeyboardText`, `volumeUp`, `volumeDown`, `toggleMute`, `play`, `pause`, `stop`, `on`, `off`, `refresh` *(probed 2.5.3.111–2.5.3.124, C-8 Pro, mock)*,
  - and `setInput` (HDMI 1 to 4, "Some TVs ignore these keys; input feedback is unavailable") and `showInputMenu` *(probed 2.5.3.124, C-8 Pro)*.
  - `sendRemoteCommand` takes 17 buttons *(probed 2.5.3.111, C-8 Pro)*,
  - now 22: `up`, `down`, `left`, `right`, `select`, `back`, `home`, `menu`, `play`, `pause`, `play_pause`, `stop`, `next`, `previous`, `volume_up`, `volume_down`, `mute`, `input`, `hdmi_1` to `hdmi_4` *(probed 2.5.3.124, C-8 Pro)*.
  - `switch`, `mute`, `volume`, `currentApp`, `networkStatus` and `ipAddress` follow the TV's own messages *(probed 2.5.3.111, C-8 Pro, mock)*;
  - `volume` did after `volumeUp` *(probed 2.5.3.124, C-8 Pro, mock)*.
- **`launchApp`** sends a URL as is and a package id as `market://launch?id=<pkg>` *(probed 2.5.3.111–2.5.3.124, C-8 Pro, mock)*.
  - Any other text was sent as a package id too (`YouTube`, `1`) *(probed 2.5.3.111, C-8 Pro, mock; false 2.5.3.124)*;
  - it is now refused with the warning "Google TV launch failed: Use an app link such as https://www.youtube.com or a package id, not an app display name", and nothing reaches the TV *(probed 2.5.3.124, C-8 Pro, mock)*.
  - A blank value logs `launch failed (IllegalArgumentException)` and keeps the session *(probed 2.5.3.111–2.5.3.124, C-8 Pro, mock)*.
  - Some TVs refuse `market://` launches: a Sony Bravia profile answers `remote_error` 7 and closes the connection 45 s later *(probed 2.5.3.111–2.5.3.124, C-8 Pro, mock)*,
    - so pass an `https://` link.
- **A lost connection.** The device didn't notice a TV that closed or reset the connection: it stayed `switch on` and `networkStatus online`, dropped commands with nothing logged above debug, and only "Start pairing" recovered it *(probed 2.5.3.111, C-8 Pro, mock; false 2.5.3.114)*.
  - Now, within 15 s of the TV going away, the device goes `networkStatus offline`, and `switch`, `volume` and `mute` leave `currentStates` with no `switch off` event (`currentApp` and `ipAddress` stay). It reconnects with the saved pairing 3 to 17 s after the TV comes back, and nothing is logged above debug *(probed 2.5.3.114–2.5.3.124, C-8 Pro, mock)*.
  - After the Sony profile closed the connection, the hub reconnected within 1 s with no `offline` event *(probed 2.5.3.124, C-8 Pro, mock)*.
    - A rule that waits for `switch off` won't fire when a TV drops off the network; test `networkStatus` instead.

## IPP Printer Integration

A built-in app, new in 2.5.3, that adds a printer as a device and polls it over IPP *(docs: [2.5.3 release notes](https://community.hubitat.com/t/167413))*.

- **The poll** is a `POST` with `Content-Type: application/ipp`, `Accept: application/ipp` and `Connection: keep-alive`, whose body is an IPP 1.1 Get-Printer-Attributes (`0x000b`) asking for `printer-name`, `printer-make-and-model`, `printer-state`, `printer-state-reasons`, `printer-state-message`, `queued-job-count`, `marker-names`, `marker-types`, `marker-colors`, `marker-levels`, `printer-pages-completed`, `printer-impressions-completed` and `printer-media-sheets-completed` *(probed 2.5.3.111–2.5.3.124, C-8 Pro, mock IPP server)*.
- **Discovery builds the URI from the mDNS `rp` value**: a Brother `_ipp._tcp` record with `rp=duerqxesz5090` gave `ipp://192.0.2.31:631/duerqxesz5090` *(probed 2.5.3.111–2.5.3.124, C-8 Pro, avahi-browse and app state)*. Some printers advertise a path they don't serve: the Brother HL-2270DW answers 404 at its `rp` path and Get-Printer-Attributes at `/ipp` *(probed 2.5.3.111, raw IPP client from a LAN host)*.
- **The device.** Attributes `printerState`, `queuedJobs`, `networkStatus`, `ipAddress`, `statusMessage`, `stateReasons` and `lastUpdated`; supplies come as child devices, so a printer that reports no `marker-*` attributes gets none *(probed 2.5.3.111–2.5.3.124, C-8 Pro, a real printer and a mock)*.
  - Poll choices are Manual only, 1, 5 and 15 minutes *(probed 2.5.3.111, C-8 Pro)*,
  - with 1 hour and 1 day added *(probed 2.5.3.124, C-8 Pro)*;
  - the default is 5, run as a cron job such as `47 3/5 * * * ?`. Changing the printer URI preference runs a refresh at once *(probed 2.5.3.124, C-8 Pro)*.
  - A real printer's 5-minute poll cost 2508 ms of device runtime over 70 minutes *(probed 2.5.3.111, C-8 Pro, `/logs/json`)*.
- **An unreachable printer.** The first failed refresh sets `networkStatus` `offline` and `printerState` `unknown` and logs one warning, "IPP printer is unavailable. Check its connection, IPP settings, and printer URI."; later failures log only at debug, and polling continues *(probed 2.5.3.111–2.5.3.124, C-8 Pro, mock IPP server)*.
  - `statusMessage`, `stateReasons` and `queuedJobs` are cleared with no event, so they read null, and `ipAddress` keeps its last value. The next good refresh sets everything back with no log line at info level.
  - A rule on `networkStatus` sees the outage; a rule on `printerState` sees `unknown`.
- **Failure timing**, from the driver's debug log: a closed port fails with `HttpHostConnectException` in 18 to 199 ms; dropped packets (a non-routable address) with `ConnectTimeoutException` after 10.0 s; a connection accepted with no reply with `SocketTimeoutException` after 10.0 s *(probed 2.5.3.111–2.5.3.124, C-8 Pro, mock IPP server)*. An unused LAN address failed with `HttpHostConnectException` in that range *(probed 2.5.3.111, C-8 Pro)*, and with `NoRouteToHostException` after 2.7 to 3.1 s *(probed 2.5.3.124, C-8 Pro)*.
- **Adding a printer by URI.** An HTTP 404 logs `IPP printer setup failed (IOException)` and shows the generic "Could not read the printer" *(probed 2.5.3.111, C-8 Pro, mock IPP server; false 2.5.3.124)*;
  - it now logs `IPP printer setup failed (Printer returned HTTP 404)` and shows "Printer returned HTTP 404. Check the printer resource path and access settings." *(probed 2.5.3.124, C-8 Pro, mock IPP server)*.
  - "Check and add printer" ignored a URI typed before the click *(probed 2.5.3.111, C-8 Pro; false 2.5.3.114)*;
  - it now uses it, logs `IPP printer added`, and refuses a URI already added with "This printer URI has already been added." *(probed 2.5.3.114, C-8 Pro, real printer; probed 2.5.3.124 for the add, mock IPP server)*.

## Power and Energy Manager

The built-in app (2.5.0 and later; its page shows version 2.0.1) holds four child apps *(probed 2.5.3.123, C-8 Pro, throwaway instances)*:

- **Energy Tracker** selects one device with the Energy Meter capability, so a device that reports only `power` can't be picked. It subscribes to nothing: a schedule at the top of each hour (`0 0 * * * ? *`) reads the device's `energy` and records the change since the last read. The first read counts from 0, so it records the device's whole total as that hour's usage; a drop in the total (a reset) is recorded as negative usage *(probed 2.5.3.123, C-8 Pro, throwaway instances on Virtual Power/Energy Meter devices, two hourly reads)*.
- **Maximum Usage** watches power, energy or time on. In power mode it selects a Power Meter and subscribes to `power`; in energy mode an Energy Meter and `energy`. The energy limit is compared with the device's reading as it stands, not with what was used since the app was set up: a 5 kWh limit turned the switch off on the first event from a meter already at 52 kWh *(probed 2.5.3.123, C-8 Pro, throwaway instances)*.
- **Load Shedder** selects one Power Meter; **Power Aggregator** selects Power Meters and creates a device for their sum *(probed 2.5.3.123, C-8 Pro, settings pages)*.

## Rule Machine

- **Deleting an action can remove a trigger's condition.** Rule Machine numbers actions and triggers separately, and the page's delete button for action N also deletes `isCondTrig.N` and `condTrig.N`, the condition of trigger N. A trigger "ONLY IF" a switch was on became unconditional after action 3 was deleted; deleting action 2 had left it alone. *(probed 2.5.3.161, C-8 Pro, throwaway rule)*.
- A rule's handle from `getChildAppsByParentId()` answers `broken()`, `triggerLabel()`, `conditionLabel()`, `actionLabelText()` and `getAllLocalVars()` *(probed 2.5.3.161, C-8 Pro, empty throwaway rule)*.
- **A Certain Time trigger is a daily cron job.** A Rule 5.1 trigger at 9:27 AM showed in `statusJson` as `allHandlerT` with schedule `0 27 9 * * ?`, and a Basic Rule Time of Day trigger as `doActions` with `0 25 9 * * ?`. With every scheduled-handler slot busy, the Basic Rule's fire, about 2 min overdue when the slots freed, was skipped, and the rule's 9:27 fire, 11 s overdue, ran at 9:27:08; both kept the next day's fire *(probed 2.5.3.144, C-8 Pro, throwaway rules, one run)*. Skipping a missed fire matches the platform's handling of any cron job (platform notes, Scheduling).
- **A rule's triggers can stop subscribing after Required Expression edits, and Update Rule does not bring the subscriptions back.** Two rules whose Required Expression had been turned off by hand had no `scheduledJobs` (a Periodic trigger) and no `eventSubscriptions` (a device trigger) *(probed 2.5.3.151, C-7, two rules found weeks later)*.
  - The triggers stayed in the rule and on its main page; the Troubleshooting Center listed the rules as having no trigger. Both had stopped running the evening their expression was edited, and the switch and hub variables it used were deleted *(probed 2.5.3.151, C-7)*.
  - Their state held `isPredicate` `true`, `editIf` `true` and `stPrimed` `false`, with `useST` empty; working rules on the same hub had neither flag set to true. Update Rule, reboots, editing the trigger, and deleting and recreating the trigger left them unsubscribed, even though the new trigger showed on the main page and in `trigDevs` *(probed 2.5.3.151, C-7)*.
  - Fix: turn Required Expression on, press its delete-expression button, then Cancel if a dialog to create a new expression opens, then Done. The trigger subscription or job came back; `editIf` was gone, `stPrimed` was `true` and `isPredicate` stayed `true`, so `isPredicate` alone does not block the trigger *(probed 2.5.3.151, C-7, both rules)*.
  - On fresh throwaway rules, none of these removed a device trigger's subscription: a false Required Expression, Update Rule while it was false, turning it off while false, and force-deleting the switch it tested (that removed only the expression's `stHandler` subscription) *(probed 2.5.3.151, C-8 Pro, Rule-5.1 5.1.8, throwaway rules and virtual switch)*.
  - **Reproduced: Required Expression turned off by a stale page while the expression is false.** With an expression defined, the main page hides the Required Expression switch; a main page rendered before that still shows it. Posting `useST` `false` from such a page while the expression was false, then Done, left the rule with no `eventSubscriptions`, `stPrimed` `false` and the expression still stored *(probed 2.5.3.153, C-8 Pro, Rule-5.1 5.1.8, throwaway rule and raw form post)*.
    - Update Rule left it unsubscribed. The fix above restored the trigger subscription and set `stPrimed` `true` *(probed 2.5.3.153, C-8 Pro, Rule-5.1 5.1.8, throwaway rule)*.
    - The main page warns against the browser's back button while editing a rule; going back to the main page after defining the expression is a likely way to get such a page *(inferred from the main page warning and the stale-page result above, browser path not run)*.
    - While the expression is false, the trigger's subscription is removed and only the expression's `stHandler` stays, with `stPrimed` `false`; this differs from the 2.5.3.151 result above *(probed 2.5.3.153, C-8 Pro, Rule-5.1 5.1.8, throwaway rule, 4 times)*. Staff describe it as the design: a rule unsubscribes from events when its Required Expression becomes false *(staff: [bravenel](https://community.hubitat.com/t/130471/6))*.
    - Removing the expression through RM's own controls re-primed the trigger every time: Delete Required Expression, Erase then Cancel Required Expression, and Erase then turning the switch off on the main page *(probed 2.5.3.153, C-8 Pro, Rule-5.1 5.1.8, throwaway rule)*.
  - A rule whose trigger and Required Expression both used Mode had only the expression's `stHandlerA` subscription to `mode`, not the trigger's `allHandler` one; test the two on different events *(probed 2.5.3.151, C-8 Pro, Rule-5.1 5.1.8, throwaway rule)*.
- **The `logging` setting** (Events, Triggers, Actions) does not gate the "Required Expression false" log line on any single option: it was still logged with only `Actions` set and with only `Events` set. Clearing every option was not tested *(probed 2.5.2.139)*.
- **A condition keeps its hub variable in use after its actions are deleted.** A rule whose only references to a hub variable were conditions marked `(unused)` on its Manage Conditions page still appeared in that variable's in-use list (Settings > Hub Variables, and the variable's `appsUsing`). Removing the actions is not enough to free the variable: also delete the unused conditions *(probed 2.5.3.133, C-7)*.
- **Set Variable "Current Date" leaves a DateTime hub variable unchanged.** Run Actions logged `Action: Set <var> to current date(<today>)` and no error, but the variable kept its old value and no variable event followed, both in Date only mode and in Date and time mode *(probed 2.5.3.147, C-8 Pro, Rule-5.1 5.1.8, throwaway rule and variable)*.
  - The Date only case fails the same way on a C-7 *(probed 2.5.3.142, C-7, throwaway rule and variable)*.
  - The same rule and Date only variable worked on 2.5.0.159 and failed after a switch to 2.5.2.139. 2.5.0.159 wrote the value without the `T` (`2026-12-0799:99:99.999-9999`) *(probed 2.5.0.159 and 2.5.2.139, C-8 Pro, one throwaway rule kept across the switch)*.
  - "Current Date and Time" writes, in both modes, but on a Date only variable it stores the time as well *(probed 2.5.3.147, C-8 Pro)*.
  - A rule cannot strip the time afterwards. "Set ONLY Time" caps its fields at 23:59, and its Erase Time button only blanks the action's time (`valTime.N` `''`). Run Actions then logs `Action: Set <var> time to ` and throws `NullPointerException: Cannot invoke method substring() on null object on line 8060`, leaving the variable unchanged *(probed 2.5.3.147, C-8 Pro, Rule-5.1 5.1.8, throwaway rule)*.
  - The cause is the value "Current Date" builds: on a local DateTime variable it stored `2026-12-0799:99:99.999-9999`, with no `T`. "Format DateTime" of it gave `*no time*`, and Set Variable → Variable from it left the hub variable unchanged, with no error *(probed 2.5.3.147, C-8 Pro, Rule-5.1 5.1.8, throwaway rule)*. 2.5.0.159 also wrote the value without the `T` and the hub variable took it, so a 2.5.1 or 2.5.2 change likely began rejecting the malformed value *(inferred from the 2.5.0.159 and 2.5.3.147 probes above)*.
  - Three actions write today as Date only and touch the hub variable once: a local DateTime variable to "Current Date and Time"; a local String variable to "Format DateTime" of it with the `yyyy-MM-dd` choice; the hub variable to "Time String" `%<string>%T99:99:99.999-9999`. The result was `2026-12-07T99:99:99.999-9999` *(probed 2.5.3.147, C-8 Pro, Rule-5.1 5.1.8, throwaway rule and hub variable)*.
  - The variable's DateTime connector is no clean substitute: its `setDate` on a Date only variable stores the wrong date (platform notes, Hub variables).
- **Send HTTP Get never reports a failure.** The action has only a URL and a delay: no headers, timeout, SSL option or variable for the response. It logs `Action: Send GET to: <url>` (`&` shown as `&amp;`) and then nothing for any outcome: an unknown host, a refused connection, a 404, a 500 or an expired certificate leave no line at any level *(probed 2.5.3.136, C-8 Pro, Rule-5.1 5.1.8, throwaway rule against a test endpoint app and httpbin.org)*.
  - It does not wait for the reply (an 8 s endpoint did not hold up the next action), and the rule's `/logs/json` count rises by one per run whatever the number of GETs, so no callback runs. It follows 301 and 302 redirects. A URL with an unencoded space is never sent, again with no log line.
  - Its requests carry the same headers as a Groovy `httpGet` (`User-Agent: Apache-HttpClient/5.5.1`, `Accept: */*`).
  - To see why a GET fails, use **Set Variable** instead (below).
- **Set Variable "Set from HTTP GET response" waits and reports.** A string variable's operations include "Set from HTTP GET response" and "…response data.text" (one field, the URL). The action holds the rule until the reply comes (a 5 s endpoint held it 5.2 s) *(probed 2.5.3.136, C-8 Pro, Rule-5.1 5.1.8, throwaway rule against httpbin.org and badssl.com)*.
  - On success the variable gets the parsed body: a JSON reply becomes a Map's `toString` (`{args={}, headers={…}, …}`), plain text the text; with "data.text" a JSON reply sets `null`. Redirects are followed.
  - A failure logs an error and ends the run, so the actions after it do not run: `java.net.UnknownHostException`, `org.apache.http.conn.HttpHostConnectException`, `com.hubitat.hub.executor.helpers.ExecutorHttpResponseException: status code: 404, reason phrase: Not Found` (any status from 400), `javax.net.ssl.SSLHandshakeException: PKIX path validation failed …`, each `on line 7887 (method appButtonHandler)` when run from Run Actions.
- **`%` in a URL is read as a variable reference.** In the "Set from HTTP GET response" URL, text between two `%` signs is replaced by that variable's value, `null` when there is none: `x=%3A&y=%2F` was sent as `x=null2F`. A lone `%` is sent as written (`q=a%3Ab` arrived as `a:b`) *(probed 2.5.3.136, C-8 Pro, Rule-5.1 5.1.8, throwaway rule against httpbin.org)*.
  - `%%`, `\%` and `%25` do not escape it: `%%3A` was sent as `null3A`, and `\%` gave a `URISyntaxException`. To send percent-encoded text, set a String variable with the "URL Encode" operation (`a:b/c d` became `a%3Ab%2Fc%20d`) and put `%var%` in the URL; the inserted value is not scanned again.
- **A device trigger with "and stays" starts its timer only if the device still has the value when the rule handles the event.** With the timer started, the rule logs `Waiting to stay 0:00:05 for Trigger: …` right after `Event: …`, even with only `Events` in its `logging` setting *(probed 2.5.3.161, C-8 Pro, Rule-5.1, throwaway rule on smoke detected for 5 s)*.
  - A driver that sent `detected` and then `clear` 0 to 12 ms later left only the two `Event:` lines: no `Waiting to stay`, no `Not triggered`. From 14 to 25 ms apart most runs, and from 40 ms both runs, logged `Waiting to stay` and then `Not triggered: … failed to stay that way` *(probed 2.5.3.161, C-8 Pro, throwaway rule and driver, 51 flashes)*. So the rule compares the device's current value, not only the event's *(inferred from the flash runs above)*.
  - A value that differs from the trigger's only by a trailing space or by case logs the same `Event:` line and never starts the timer *(probed 2.5.3.161, C-8 Pro, throwaway rule and driver)*.
  - The pending stay is in app state as `waitingStay.<trigger>.<deviceId>`. Done or a pause during the stay drops it. After a stop or a disable during the stay the entry remains with no job: a `clear` event removes it and logs `Not triggered`, and a new `detected` logs `Still waiting to stay` with a negative time and does not trigger *(probed 2.5.3.161, C-8 Pro, throwaway rule)*.
- **A Wait for event with "All of these?" can end twice, and the actions after it then run twice in parallel.** Seen when the last two devices change within a few ms of each other, in two ways *(probed 2.5.3.148, C-8 Pro, throwaway rule: Wait on two virtual switches, all turn off, 15 s timeout, both turned off together)*:
  - Both handlers log `Wait Event:` before the first `Wait over:`. This happened in 9 of 80 runs whatever followed the Wait (nothing, a Delay, a device command), and 8 of those 9 ended the Wait twice *(probed 2.5.3.148, C-8 Pro, throwaway rule)*.
  - A handler that logs `Wait Event:` after `Wait over:` ends the Wait again while the run that resumed from the Wait has not reached a Delay or the end of the rule *(probed 2.5.3.148, C-8 Pro, throwaway rule and driver)*:
    - With an 800 ms blocking device command right after the Wait, a handler arriving 205–313 ms after `Wait over:`, during that command, ended it again 17 of 17 times.
    - With a 0.01 s Delay before the same command it was ignored 36 of 36 times, 2 of them arriving during the command (244 and 249 ms). With nothing after the Wait, it was ignored 18 of 18 times. Only Delay was tested as the action that closes the window.
    - The same sequence appears with Sonos speakers, where `playTrackAndRestore` ran between `Wait over:` and the next Delay *(reported: [forum 168014](https://community.hubitat.com/t/168014), 2.5.3.148, log screenshot)*.
  - In the two copies, `%device%` gave the two different devices when read right after the Wait, and the same device when read after a Delay and a device command *(probed 2.5.3.148, C-8 Pro, throwaway rule)*.
  - The Wait's event subscriptions do not linger. In a run with no race, `statusJson` showed them gone no later than 400 ms after `Wait over:`, while the resumed run was still in a 2 s device command and before any Delay; with a 0.01 s Delay right after the Wait, the timing was the same. A switch event sent about 1 s after `Wait over:` produced no `Wait Event:` line, 20 of 20 times *(probed 2.5.3.148, C-8 Pro, throwaway rule and driver)*.
  - The pending Wait lives in app state as `waitEvents` (`[{"j": -1, "n": 1}]` while waiting, `[]` otherwise). In the database it stayed pending after `Wait over:` and through a 2 s device command, and was cleared only after the run reached the next Delay, while the subscriptions were gone within 200 ms of `Wait over:` (6 of 6 runs, `statusJson` polled every ~150 ms) *(probed 2.5.3.148, C-8 Pro, throwaway rule and driver)*.
  - So a late handler ended the Wait again exactly while `waitEvents` was still pending in the database, and was ignored once it was cleared *(inferred from the late-handler results and the `waitEvents` timing above, measured in separate runs)*.
  - The late handlers that ended the Wait again were for device events logged within a few ms of the event that ended it *(probed 2.5.3.148, C-8 Pro, throwaway rule)*.

## Samsung TV Integration

A built-in app, new in 2.5.3, that adds a Samsung Tizen TV as a device and controls it over the TV's remote websocket *(docs: [2.5.3 release notes](https://community.hubitat.com/t/167413))*. The TV side is in the [device reference](hubitat-device-reference.md#samsung-tizen-tvs). Tested against a mock TV only.

- **The device** reports `switch`, `networkStatus`, `connectionStatus` and `ipAddress`, and has the commands `connect`, `disconnect`, `initialize`, `pair`, `on`, `off`, `refresh`, `sendRemoteCommand`, `showInputMenu`, `volumeUp`, `volumeDown`, `toggleMute`, `play`, `pause` and `stop`. It polls every 30 s by default *(probed 2.5.3.133, C-8 Pro, mock)*.
  - No command opens an app or takes an app ID; `sendRemoteCommand` takes a key name *(probed 2.5.3.161, C-8 Pro, the device's command list)*.
- **Discovery** lists a TV that is on, and with none answering the page says "No compatible Samsung TVs found" *(probed 2.5.3.133, C-8 Pro, mock)*.
  - On 2.5.3.111 it sent one SSDP `M-SEARCH` for `urn:samsung.com:device:RemoteControlReceiver:1` (MX 4), then `GET :8001/api/v2/` to each host that answered *(probed 2.5.3.111, C-8 Pro, mock and capture)*.
  - A TU7000 does not answer that search type (device reference), so its IP had to be typed. On 2.5.3.133 a LAN host saw neither an `M-SEARCH` nor an mDNS query from the hub during a search that found the mock, so how it searches now is not known *(probed 2.5.3.133, C-8 Pro, mock and capture)*.
- **Pairing.** `pair` opens the remote socket on 8002 and logs "Samsung TV pairing requested. Select Allow on the TV within one minute."; `connectionStatus` is `awaitingApproval` during the TV's prompt and `connected` after it *(probed 2.5.3.111–2.5.3.133, C-8 Pro, mock)*. Before pairing, keys log the warning "Samsung TV remote is not ready. Turn on the TV, connect or pair, and retry the command." and `off` logs "Connect or pair the Samsung TV before requesting Off." *(probed 2.5.3.133, C-8 Pro, mock)*.
- **A refused prompt.** On 2.5.3.111 it set `connectionStatus denied` and blocked reconnecting until Pair was pressed *(probed 2.5.3.111, C-8 Pro, mock; false 2.5.3.133)*. On 2.5.3.133 `connectionStatus` goes back to `disconnected`, and `connect` or a key opens a new socket and asks the TV again *(probed 2.5.3.133, C-8 Pro, mock)*.
- **Two sockets at once.** In 3 of 8 allow prompts a second socket opened 1 to 4 s after the first, while the first waited for the answer *(probed 2.5.3.133, C-8 Pro, mock)*. On 2.5.3.111 a `refresh` that overlapped a poll opened two sockets *(probed 2.5.3.111, C-8 Pro, mock)*; a `refresh` sent as the poll ran opened one, in 3 tries *(probed 2.5.3.133, C-8 Pro, mock)*.
- **Keys.** `sendRemoteCommand`, `volumeUp`, `toggleMute`, `play` and `showInputMenu` reach the TV as `ms.remote.control` `Click`s of `KEY_INFO` (as sent), `KEY_VOLUP`, `KEY_MUTE`, `KEY_PLAY` and `KEY_SOURCE` *(probed 2.5.3.111–2.5.3.133, C-8 Pro, mock)*.
- **Power off.** On 2.5.3.111 `switch` followed `PowerState` only: after `off` it stayed `on` until a poll failed (46 s), then the attribute left `currentStates` with no `switch off` event, so a rule triggered by switch off would not fire *(probed 2.5.3.111, C-8 Pro, mock; false 2.5.3.114)*. Now `off` sends `KEY_POWER`, and `switch off` and `connectionStatus disconnected` follow within about 1 s and `networkStatus offline` within 10 s *(probed 2.5.3.114–2.5.3.133, C-8 Pro, mock)*.
- **A TV without `PowerState`.** On 2.5.3.111 the device had no `switch` attribute and refused `off` with "power is unknown. Off was not sent" *(probed 2.5.3.111, C-8 Pro, mock; false 2.5.3.133)*. On 2.5.3.133 `off` connects if needed, sends `KEY_POWER` and sets `switch off`, and a connected remote sets `switch on` *(probed 2.5.3.133, C-8 Pro, mock)*. Keys work after `connect` *(probed 2.5.3.111–2.5.3.133, C-8 Pro, mock)*.
- **The Frame (2024).** On 2.5.3.111 `off` sent a short `KEY_POWER`, which on a Frame only enters art mode *(probed 2.5.3.111, C-8 Pro, mock; false 2.5.3.114)*. Now it sends `KEY_POWER` as `Press`, then `Release` 3.0 s later, which puts the TV in standby *(probed 2.5.3.114–2.5.3.133, C-8 Pro, mock whose Frame model comes from [ha-samsungtv-smart](https://github.com/ollo69/ha-samsungtv-smart) notes, no real Frame)*.
- **Port 8002 only.** The remote socket never falls back to plain `ws` on 8001, even for a TV that reports `TokenAuthSupport` `false` and answers 404 on 8002: `connect`, `pair`, `refresh` and keys log "Expected HTTP 101 response but was '404 Not Found'" at debug, and the only line above debug is the "remote is not ready" warning. REST on 8001 keeps working, so the device still reports power *(probed 2.5.3.111–2.5.3.133, C-8 Pro, mock)*.

## Thermostat Scheduler

How Rule Machine drives it, and how its Away and EcoMode behave, is under [Controlling one app from another](hubitat-platform-apps.md#controlling-one-app-from-another). Also seen, with built-in 2.0.3:

- **Rule Machine's "Set Thermostat Scheduler" action** (actType `lockActs`, actSubType `getSetThermostatScheduler`, field `thermSched.N`) offers `setEcoMode`, `setEcoOffset`, `setHold`, `setSchedTime`, `setTimeAway`, `setThermSched` (Activate Scheduled Setpoints) and `setSchedDay` *(probed 2.5.2.128)*.
- **A restriction switch with "Turn thermostats off when restricted"** stores the thermostat's mode in `state.restrictedThermMode`, turns the thermostat off, and puts the mode back when the restriction lifts, logging "Thermostat mode set to heat due to end of restriction". It does not apply the period's setpoints again when the restriction lifts *(probed 2.5.2.128)*.
- **Turning EcoMode off restores the setpoint stored before EcoMode**, and a cloned scheduler carries that stored setpoint over from its source *(probed 2.5.2.128)*.
- **The integrated Mode Manager shows its Away panel only for the mode named "Away"**; a renamed mode got the ordinary editor *(probed 2.5.2.128)*.
- **"Variable time" with a DateTime hub variable made the page throw ArrayIndexOutOfBounds on every render** (line 600). Whether an empty variable and a valid one behave differently was not reproduced *(probed 2.5.2.128)*.
