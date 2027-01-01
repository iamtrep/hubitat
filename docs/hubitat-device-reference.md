<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Hubitat device reference

Per-device / per-vendor protocol facts learned from working with these devices on Hubitat —
cluster maps, attribute encodings, and quirks. Reverse-engineered, not vendor-official; may
change with device firmware. Corroborating sources (Zigbee2MQTT, ZHA, deCONZ) are noted where
they exist. How the hub itself handles these protocols is in the [`zigbee` helper
reference](hubitat-zigbee-helper.md) and the [platform notes](hubitat-platform-notes.md).
Every fact carries an evidence mark ([EVIDENCE.md](EVIDENCE.md)).

**Sections**

- [Xiaomi / Aqara (lumi FF01)](#xiaomi--aqara-lumi-ff01)
- [Sinopé](#sinopé)
- [Stelpro Allia (HT402)](#stelpro-allia-ht402)
- [Stelpro Orléans (ST218)](#stelpro-orléans-st218)
- [IKEA window blinds](#ikea-window-blinds)
- [IKEA TRADFRI LED drivers](#ikea-tradfri-led-drivers)
- [Fujitsu / Ayla (FGLair)](#fujitsu--ayla-fglair)
- [Blink (cloud)](#blink-cloud)
- [Philips Hue](#philips-hue)
- [ThirdReality 3RPL01084Z](#thirdreality-3rpl01084z)
- [ThirdReality 3RSP plugs](#thirdreality-3rsp-plugs)
- [ThirdReality 3RDP01072Z dual plug](#thirdreality-3rdp01072z-dual-plug)
- [ThirdReality vibration sensor](#thirdreality-vibration-sensor)
- [ThirdReality 3RWS18BZ leak sensor](#thirdreality-3rws18bz-leak-sensor)
- [Linptech / Moes ES1 (Tuya TS0225 presence sensor)](#linptech--moes-es1-tuya-ts0225-presence-sensor)
- [Universal Electronics / Visonic URC4460BC0 (Xfinity contact sensor)](#universal-electronics--visonic-urc4460bc0-xfinity-contact-sensor)
- [Ring Alarm contact sensors (Z-Wave)](#ring-alarm-contact-sensors-z-wave)
- [Matter](#matter)
- [Android TV / Google TV (Remote protocol v2)](#android-tv--google-tv-remote-protocol-v2)
- [Samsung Tizen TVs](#samsung-tizen-tvs)
- [Brother HL-2270DW (IPP)](#brother-hl-2270dw-ipp)
- [Ecobee (cloud API)](#ecobee-cloud-api)
- [Awair Element (local API)](#awair-element-local-api)
- [Airthings (cloud API)](#airthings-cloud-api)
- [Hubitat hubs](#hubitat-hubs)

## Xiaomi / Aqara (lumi FF01)

Xiaomi/Aqara `lumi.*` endpoints report a manufacturer-specific TLV blob in the `0xFF01`
attribute of cluster `0x0000` (Basic) *(community: [zigbee-herdsman-converters `lumi.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/lib/lumi.ts))*. The frames are mfr-specific Report Attributes: frame
control `0x1C`, manufacturer `0x115F` (Lumi), command `0x0A` *(probed firmware not recorded, C-7, MCCGQ11LM captures, July 2026; community: [zigbee-herdsman-converters `lumi.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/lib/lumi.ts))*.

**TLV layout.** The first byte is the payload length; the remainder is a sequence of
`{tag, dataType, value}` records with the value stored little-endian *(probed firmware not recorded, C-7, MCCGQ11LM captures, July 2026; community: [zigbee-herdsman-converters `lumi.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/lib/lumi.ts))*.

**The two-path length-prefix gotcha.** The FF01 check-in reaches a driver's `parse()` by two
paths that differ in how the ZCL char-string length prefix is handled — calibrate on one and
you silently corrupt the other *(probed firmware not recorded, C-7, MCCGQ11LM captures, July 2026)*:

- **Standalone check-in** — the frame carries `attrId 0xFF01` only. It arrives as the raw
  `description` string (`attrId: FF01`), and its `value:` field **includes** the length-prefix
  byte (e.g. `1D0121…`). Match it with the `description.contains("attrId: FF01")` string branch
  and skip the prefix *(probed firmware not recorded, C-7, MCCGQ11LM captures, July 2026)*.
- **Button / reset press** — the frame carries `attrId 0x0005` (ModelIdentifier) **plus**
  `0xFF01`. Here `0x0005` is primary and the FF01 rides in `descMap.additionalAttrs` (from
  `zigbee.parseDescriptionAsMap`), where the platform has **already stripped** the prefix
  ([helper reference](hubitat-zigbee-helper.md)) and decoded the rest to **text**, one Latin-1
  character per byte, `0x00` bytes included (`\u0001!…` for the bytes `0121…`). Convert each
  character back to two hex digits, then re-add a placeholder byte so this path aligns with the
  standalone one; `Integer.parseInt(…, 16)` on the text throws `NumberFormatException` *(probed 2.5.2.135–2.5.3.124, C-8 Pro, throwaway driver, a reported MCCGQ11LM press frame)*.

Align both paths on **`strPosition = 2`** (skip a two-hex-char prefix). The trap: a
descMap-derived sample (prefix already stripped) tempts you to set `strPosition = 0`,
which then misparses every standalone check-in (which arrives `1D0121…`, with the prefix).
Keep the parser prefix-skipping and normalize the stripped path instead *(inferred: from the two paths above)*.

**Frame shapes**:

| Shape | Attributes present | Meaning |
|---|---|---|
| Standalone check-in | `0xFF01` only | Periodic status/heartbeat |
| Button / reset press | `0x0005` + `0xFF01` | Press event; discriminator = `additionalAttrs` contain `FF01` |
| Join announce | `0x0005` + `0x0001` (ApplicationVersion) | Rejoin; update model/appVersion, emit **no** button event |

The shapes are those seen from MCCGQ11LM: a short press sends the press shape, a long press the join shape *(probed firmware not recorded, C-7, MCCGQ11LM captures, July 2026)*. On the MCCGQ11LM a single reset-button press (`0x0005` + `0xFF01`) is the "Effective Range Test" maintenance signal, so do not automate on it; a 3 s press rejoins (`0x0005` + `0x0001`) and sends no button event *(probed firmware not recorded, C-7, one MCCGQ11LM)*.

A WSDCGQ11LM differs. A short press sends two frames, 10 to 115 ms apart and with consecutive ZCL sequence numbers: a standalone `0xFF01` check-in with the sensor values, then a `0x0005` report carrying the model string alone (payload `…0A0500420C6C756D692E77656174686572`), neither manufacturer-specific *(probed 2.5.3.118, C-7, radio capture of two WSDCGQ11LM, two presses, and one press with trace logging; probed firmware not recorded, C-7, radio capture, one WSDCGQ11LM, one press, June 2026)*.

Another owner's WSDCGQ11LM does the same, the two descriptions 8 ms apart *(reported: a user's driver debug log, 2.5.3.123, C-8 Pro, November 2026)*.

Presses on a third sensor put no `0x0000` frame on the air that the hub received, only measurement reports *(probed 2.5.3.118, C-7, radio capture, one WSDCGQ11LM)*.

A rejoin sends a device announce, then `0x0005` + `0x0001`, then the `0xFF01` check-in *(probed firmware not recorded, C-7, radio capture, one WSDCGQ11LM, September 2026)*.

The MCCGQ11LM press frame is manufacturer-specific (`0x115F`) *(probed firmware not recorded, C-7, radio captures of one MCCGQ11LM, five presses, July 2026)*.

A DJT11LM (`lumi.vibration.aq1`) short press bundles the same way, `0x0005` with the model string and then the `0xFF01` record: `…0500 42 12 6C756D692E766962726174696F6E2E617131 01FF 42 2E 0121A90B 032819 0421A813 05217800 06240200000000 08210803 0A219B45 98212D00 99219D00 9A25E3FFFE030901`, a 46-byte check-in with tags `01` (2985 mV), `03`, `04`, `05`, `06`, `08`, `0A`, `98` (uint16, 45), `99` (uint16, 157) and `9A` (uint48) *(reported: a user's driver debug log, 2.5.3.123, C-8 Pro, November 2026)*.

Read as three signed 16-bit little-endian values, tag `9A` is -29, 1022, 265, which fits an accelerometer at rest with about 1 g on one axis *(inferred: from the bytes above)*.

To tell the two WSDCGQ11LM `0x0005` reports apart in a driver: for the press, `parseDescriptionAsMap` returns no `additionalAttrs` key; for the rejoin it returns an empty `additionalAttrs` list, because the `0x0001` record after a 12-byte string is too short for it to decode ([helper reference](hubitat-zigbee-helper.md)), so the application version in that frame is never delivered *(probed 2.5.3.124, C-8 Pro, the two captured frames replayed through `parse()`)*.

**Per-model tag table — tag IDs are reused with different meanings per model; do NOT copy a
decoder across models.** Authoritative cross-check: Zigbee2MQTT `zigbee-herdsman-converters`
`src/lib/lumi.ts`, function `numericAttributes2Payload`:

| Tag | Encoding / meaning | Notes |
|---|---|---|
| `0x01` | battery voltage (mV, ÷1000) | |
| `0x03` | device / chip temperature (INT8 °C) | internal, not ambient |
| `0x05` | **power outage count** (cumulative) | community drivers mislabel this "RSSI dB" — it is not radio quality |
| `0x06` | Xiaomi proprietary counter (UINT40) | community drivers mislabel this "LQI"; Z2M calls it `trigger_count` on some models — model-specific, do not hard-label |
| `0x0A` | context-dependent | parent DNI (network id) on some models; `switch_type` on others |
| `0x64` | model-specific | contact (0=closed/1=open) on `lumi.sensor_magnet.aq2`; **temperature** on `lumi.weather` |
| `0x65` | model-specific | humidity on `lumi.weather`; illuminance/battery on others |
| `0x66` | model-specific | pressure on `lumi.weather`; battery/etc. on others |

The table follows `lumi.ts` *(community: [zigbee-herdsman-converters `lumi.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/lib/lumi.ts))*.

The reuse of `0x64/0x65/0x66` is the crux: same tag ID, different sensor per model. Check the
per-model mapping in `lumi.ts` before reusing a decoder on a sibling device *(community: [zigbee-herdsman-converters `lumi.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/lib/lumi.ts))*.

**The daily rise of `0x05` can show a failing battery; the total does not** *(inferred: from the seven sensors below)*.

- One WSDCGQ11LM rose about 1 a day, then about 165 a day over its last ten days of reports, while its battery still read 2.955 V. It then went silent; that its battery was the cause is not confirmed *(probed firmware not recorded, `/zigbeeLogsocket` captures, May 2026 to January 2027)*.
- Another WSDCGQ11LM rose about 40 a day until its battery was replaced, then not at all in seven weeks *(probed firmware not recorded, `/zigbeeLogsocket` captures, May 2026 to January 2027)*.
- Two more WSDCGQ11LM rose by 50 or less in six months, one of them at 2.905 V, and a third by 0 in two weeks on a new battery *(probed firmware not recorded, `/zigbeeLogsocket` captures, May 2026 to January 2027)*.
- Two contact sensors with good batteries rose by 13 and 20, the first within a day while it was being re-paired: a single jump shows nothing *(probed firmware not recorded, `/zigbeeLogsocket` captures, May 2026 to January 2027)*.

**Community mislabels to unlearn:** `0x05` is a power-outage counter, **not** RSSI; `0x06` is a
proprietary counter, **not** LQI *(community: [zigbee-herdsman-converters `lumi.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/lib/lumi.ts))*. The original community port introduced both and every
downstream driver copied them *(community: [veeceeoh/xiaomi-hubitat](https://github.com/veeceeoh/xiaomi-hubitat))*.

**No Zigbee keep-alive, so re-parenting is out of the driver's hands.** Aqara `lumi` devices implement no Zigbee
keep-alive, so a strict parent ages them out of its child table, and they then rejoin onto whatever router is
strongest at that moment, or go **offline**. Retention is network-layer child-aging and depends on the parent's
tolerance; there is no driver lever for parenting *(inferred: research summary of the Aqara manual and FAQ, deCONZ REST docs, zigbee-herdsman-converters and Silicon Labs material, no capture)*.
A short press of the reset button was seen to move one MCCGQ11LM to another parent without a re-pair, by a mechanism not identified *(probed firmware not recorded, C-7, `/zigbeeLogsocket` capture, July 2026)*.

- **Routers differ in whether they keep a sleepy MCCGQ11LM as a child.** A ThirdReality 3RDP01072Z plug held one for over 8 h at LQI 255 with a flat check-in cadence. A Sinopé DM2500ZB dimmer aged one out after a single check-in, also at LQI 255, so the loss was not a weak link *(probed firmware not recorded, C-7, `/zigbeeLogsocket` captures and the coordinator's child and neighbor tables)*.
  - An IKEA TRETAKT plug held none (0 children) although it was among the routers closest to the sensor, and a Stelpro HT402 held one only briefly (LQI 165).
  - Identify a router's make from its device data, not from the label it was given.

The MCCGQ11LM reads no Time cluster (`0x000A`) and sends no unanswered reads, so a driver has no application-layer lever for its retention *(probed firmware not recorded, C-7, captured traffic of two sensors)*.

Pinning a sensor to the coordinator takes a full hold-to-reset (LED triple blink) with the sensor next to the hub, so the coordinator is the only or strongest parent it hears; a short press is a check-in, not a join, so it cannot steer parenting. The coordinator's child table lists the sensor only when it is a direct child. One sensor pinned this way stayed on the coordinator through a night of 50-minute check-ins *(probed firmware not recorded, C-7, one MCCGQ11LM)*.

**`lumi.weather` truncates pressure MeasuredValue to whole hPa; ScaledValue carries 0.1 hPa.** One cluster
`0x0403` report carries MeasuredValue (`0x0000`, INT16), Scale (`0x0014`, INT8) and ScaledValue (`0x0010`, INT16).
Raw `…0403 1C 0000 29 D103 1400 28 FF 1000 29 3326` gives MeasuredValue 977 (hPa), Scale `FF` (−1) and ScaledValue
9779, which is 977.9 hPa as hPa = ScaledValue × 10^Scale; the FF01 check-in tag `0x66` sent 97811 Pa just before.
A driver that reads MeasuredValue alone reports 97.8 kPa from the check-in, then 97.7 kPa from the cluster report
*(probed 2.5.2.139, C-7, one WSDCGQ11LM, driver logs and device events)*. zigbee2mqtt computes
hPa = ScaledValue / 10^Scale / 100 for this model, which gives the same value at Scale −1
*(community: [zigbee-herdsman-converters `fz.pressure`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/converters/fromZigbee.ts))*.
Scale is two hex characters, not four, so it can't go through a 4-character byte flip *(inferred: from the INT8 encoding above)*.

- **WS-USC01 (`lumi.switch.b1laus01`, no neutral; EU WS-EUK01 is `lumi.switch.l1aeu1`) reports no on/off over standard ZCL until event mode is written.** *(probed firmware not recorded, C-7, one no-neutral switch; community: [zigbee-herdsman-converters `lumi.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/lib/lumi.ts) for the attribute id)*
  - The relay actuates but the switch never reports its state on cluster `0x0006`, so on the stock Generic Zigbee Switch driver the command-retry watchdog sees no confirmation and warns `command "on()" failed after 5 retries`.
  - Writing `0xFCC0`/`0x0009` = 1 (manufacturer code `0x115F`) at configure makes it report; a read of `0x0006`/`0x0000` after each command gives a no-op command a confirmation.

The heartbeat is attribute `0xFCC0`/`0x00F7`, an octet string of `[tag][type][little-endian value]` records. Tag `0x05` is a reboot count: each increment coincided with a Device Announce (a rejoin) in a capture, so it counts restarts. Tag `0x0A` is the parent's network address, which matched the parent's neighbor-table entry for the switch *(probed firmware not recorded, C-7, one switch against a capture)*.

Zigbee2MQTT maps tag `0x05` as a power-outage count and leaves `0x0A` unmapped *(community: [zigbee-herdsman-converters `lumi.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/lib/lumi.ts))*.

The no-neutral switch is a sleepy end device (receiver off when idle) *(probed firmware not recorded, C-7, one switch)*.

The with-neutral sibling `lumi.switch.b1naus01` is a mains-powered router that reports `0x0702` and `0x0B04` metering every 10 s, which the no-neutral model does not have *(probed firmware not recorded, one with-neutral switch)*.

**The hub ships Aqara drivers.** Its built-in driver list (`GET /device/drivers`, namespace `hubitat`) includes Aqara Zigbee drivers for the Weather Sensor, Contact Sensor, Water Sensor, Vibration Sensor, Mini Switch, Double Rocker and Relay, Smart Plug, Curtain E1, Opple button, FP1E and LED Strip T1, and drivers for Aqara Matter P2 devices *(probed 2.5.3.118–2.5.3.119)*.

## Sinopé

**A DM2500ZB dimmer turned on reports level 0 first, then the real level.** After `on` from off
(at a stored 30 %), the frames were an on/off report (on), a level report of 0x00, and about 1.5 s later a level
report of the real value (0x4C). `off` sent one on/off report and no level change. So the first level report
after `on` is a transient 0, and logic that treats the first report after a command as the command's result
picks the 0 *(probed 2.5.2.134, one DM2500ZB, `/zigbeeLogsocket`)*.

**A DM2500ZB dimmer reports levels while it fades, and its last level after an off depends on how it was turned off.**
At a stored 60 %, an `off` command was followed within about 1 s by a level of 56–59 % and about 4.5 s later
by the stored 60 %. A short Down press reported 59 %, then off, then 0 % about 4 s later. A short Up press
from off reported on, 12 %, then 60 % about 5 s later. The button report arrives before the first level report
*(probed 2.5.2.139, three DM2500ZB, device event history over two days)*.

**On a DM2500ZB, `0xFF01`/`0x0090` does not follow the load.** While on at 60 %, it rose by exactly 1800 every
30 minutes on three dimmers driving different lights, and it stayed flat while off
*(probed 2.5.2.139, three DM2500ZB, logged energy events over two days)*.
The lights and dimmers have no power-measurement cluster: their attribute table lists `0x0090` as
currentSummationDelivered in Wh and a writable ConnectedLoad (`0xFF01`/`0x0119`, uint16, watts, 0 = none)
*(community: [claudegel/sinope-zha README](https://github.com/claudegel/sinope-zha) at `7902729`, lights and dimmer table)*.
**`0x0090` counts seconds on, not Wh, and ConnectedLoad does not change it.** After ConnectedLoad was written to
100 W (Write Attributes status 0, read back as `0x0064`), the counter still rose one unit per second while on:
517 s on gave +519, the same rate as before the write, when the driver had never set ConnectedLoad *(probed 2.5.2.139, one DM2500ZB, trace logs)*.
**The standard Metering cluster (`0x0702`) holds a separate energy counter.** Discover Attributes lists `0x0000`
CurrentSummationDelivered (uint48), `0x0200` Status, `0x0300` UnitOfMeasure, `0x0301` Multiplier, `0x0302` Divisor,
`0x0303` SummationFormatting, `0x0306` MeteringDeviceType and `0xFFFD`; there is no `0x0400` InstantaneousDemand
(a read answers status `0x86`). UnitOfMeasure is 0 (kWh), Multiplier 1 and Divisor 1000, so the counter is in Wh.
It read 45 with ConnectedLoad at 100 W, and the device sends it in an unsolicited Report Attributes
*(probed 2.5.2.139, one DM2500ZB, ZCL reads from another device and `/zigbeeLogsocket`)*.
With ConnectedLoad at 100 W it rose 6 in 300 s on at 60 %, and three devices with no ConnectedLoad reported 0
*(probed 2.5.2.139, one DM2500ZB at 100 W and three devices at 0, `/zigbeeLogsocket`)*.
**The estimate scales with the dim level: Wh = ConnectedLoad × time on × level.** At 100 W, 630 s at 100 % added 18 Wh
(17.5 expected) and 635 s at 30 % added 5 Wh (5.3 expected; full load would give 17.6), within the counter's 1 Wh step
*(probed 2.5.2.139, one DM2500ZB, device events)*.
**Configure Reporting on `0x0702`/`0x0000` needs a reportable change.** Without one, the DM2500ZB and SW2500ZB answer
status `0x85` (INVALID_FIELD); with min 60 s, max 1800 s and change 10 they answer `0x00`
*(probed 2.5.2.139, one DM2500ZB and one SW2500ZB, `/zigbeeLogsocket`)*.
Sinopé's own app shows a light switch or dimmer in its energy graphs only when it has a load reader or a
connected load entered in its settings, and its DM2500ZB page offers a usage graph in minutes *(docs: Sinopé support,
[device not in consumption graphs](https://support.sinopetech.com/en/neviweb/2.2.1.1/),
[configure your DM2500ZB](https://support.sinopetech.com/en/neviweb/2.1.2.1.1/))*.
The Neviweb integration for Home Assistant reads a user-set wattage (`loadWattOutput1`) for the DM2500ZB (model 2131)
and a measured `wattageInstant` only for the DM2550ZB (model 2132) *(community: [claudegel/sinope-130](https://github.com/claudegel/sinope-130) at `0d0d67c`, `light.py`)*.

**The SW2500ZB and DM2500ZB paddle report (`0xFF01`/`0x0054`) sends a press-down code before the gesture code.**
Up: 1 press-down, 2 single tap, 3 hold, 4 double tap; Down: 17, 18, 19, 20 (hex `11`–`14`)
*(community: [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/cbc26f0/src/devices/sinope.ts), `actionReport` lookup)*.
One short Down press on a SW2500ZB sent `11` then `12`, 120 ms apart, so a driver that maps the press-down
code to `pushed` also fires it ahead of every hold and double tap *(probed 2.5.2.139, one SW2500ZB, device event history)*.
Whether a hold ends with a further code is untested.

**Device-temperature cluster differs by product line — mutually exclusive, each line lacks the
other's cluster.** Verified against claudegel/sinope-zha `switch.py` input-cluster lists and Z2M
`sinope.ts` *(community: [claudegel/sinope-zha](https://github.com/claudegel/sinope-zha), [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/sinope.ts))*:

- **Water valves (VA4200ZB / VA4201ZB / VA4220ZB / VA4221ZB)** — temperature on Temperature
  Measurement cluster **`0x0402`** (=1026), signed int16 in 1/100 °C. Cluster `0x0002` is
  absent. This is a device-temperature probe, not water temperature. (Z2M's VA4220ZB doesn't
  bind/report it; claudegel exposes `0x0402` as a plain temperature sensor.) *(community: [claudegel/sinope-zha](https://github.com/claudegel/sinope-zha), [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/sinope.ts))*
- **Switches / dimmers (SW2500ZB / DM2500ZB)** — temperature on Device Temperature
  Configuration cluster **`0x0002`** (whole-degree), no `0x0402` *(community: [claudegel/sinope-zha](https://github.com/claudegel/sinope-zha), [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/sinope.ts))*. This is an internal
  self-heating chip temperature, roughly a dozen °C above ambient *(unmarked)* — best surfaced as a custom
  `deviceTemperature` attribute rather than the standard `temperature` *(inferred: the reading is internal, not ambient)*.

So "read device temp from the same cluster across Sinopé drivers" is wrong: valve = `0x0402`,
switch/dimmer = `0x0002` *(community: [claudegel/sinope-zha](https://github.com/claudegel/sinope-zha), [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/sinope.ts))*.

- **Valve flow rate (FS4220/FS4221 sensor) is the average since the previous rate report, and drops to 0 within seconds of a stop.** *(probed 2.5.2.129, valve firmware `119C-0026-00010203`, 30 days of logged events)*
  - With the custom `Sinope_VA422xZB` driver's reporting config (`0x0702`/`0x0400`, mL/h, min 5 s, max 300 s), 30 days of logged events (to 2026-10-05; hub 2.5.2.129, valve firmware `119C-0026-00010203`) show: reports every 5–7 s while water flows; a 0 report 5–7 s after the last nonzero one at all 657 stops, valve open, none later; a 0 every 300 s while idle.
  - During flow that window is the 5–6 s report spacing. The one exception is the first report of a draw: it arrives a median 56 s after the last idle 0 yet reads about 73% of the next report, so it covers only the last few seconds, not the idle gap.
  - Holding each reading until the next report integrates to within 2% of the cumulative volume counter (`0x0702`/`0x0000`, mL, uint48), which the device does report.

The system driver behaved differently in January 2023 ([forum topic 96701](https://community.hubitat.com/t/96701), posts 52–66): no zero followed a stop, and the last value stayed until the valve closed, `configure()` ran, water flowed again, or more than about 12 hours passed *(probed firmware not recorded, our screenshots in [forum topic 96701](https://community.hubitat.com/t/96701), posts 52–66)*.

Why the system driver gets no zero is unverified (its reporting config was not inspected). The driver's `rateFromVolume` attribute is the volume-difference-over-time cross-check from that investigation; it is development-only and resets to 0 on a zero `rate` report (0.0.10) *(inferred: from `drivers/sinope/Sinope_VA422xZB.groovy` 0.0.10)*.

**Valve battery: the percentage attribute reads 0; derive it from voltage.** A read of Power Configuration `0x0001`/`0x0021` (battery percentage remaining) returns status success, uint8 `0x00`. In the same refresh, `0x0020` (battery voltage, 1/10 V) returned `0x3E` (6.2 V) *(probed 2.5.2.139, valve firmware `119C-0026-00010203`, Zigbee log capture of a `refresh()`)*.

The pack is 4× AAA. The `Sinope_VA422xZB` driver maps voltage linearly from 5.6 V to 7.2 V (0–100 %), which is 4× the 1.4–1.8 V lithium range *(spec: [Energizer L92 datasheet](https://data.energizer.com/pdfs/l92.pdf))*.

Fresh alkaline cells sit near 1.5–1.6 V, so a new alkaline pack reads well short of 100 % on that scale *(inferred: alkaline voltage against the lithium mapping)*.

One user with fresh alkaline cells saw 25 % *(reported: [forum topic 166638](https://community.hubitat.com/t/166638/3))*.

Zigbee2MQTT's VA4220ZB also ignores the percentage and maps voltage linearly from 5.4 V to 6.8 V; ZHA shows `0x0021` as-is *(community: [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/sinope.ts), [claudegel/sinope-zha `switch.py`](https://github.com/claudegel/sinope-zha))*.

**Thermostat model lines and the G2 variant.** Two distinct hardware platforms; a second-gen
(G2) variant exists on only one of them:

- **TH1123ZB / TH1124ZB** — line-voltage (baseboard/convector). **Has** G2 variants
  (`TH1123ZB-G2`, `TH1124ZB-G2`). G2 hardware uses a `Backlight` enum (`On_demand=0x00`,
  `Always_on=0x01`, `Bedroom=0x02`) instead of the original `Simplebacklight` (`On_demand=0x00`,
  `Always_on=0x01`) *(community: [claudegel/sinope-zha](https://github.com/claudegel/sinope-zha), [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/sinope.ts))*.
- **TH1300ZB / TH1320ZB(-04)** — floor-heating thermostats with GFCI + relay. **No G2 variant.**
  Always `Simplebacklight`. Confirmed by both Z2M (`sinope.ts`) and claudegel (`thermostat.py`
  TH1300ZB quirk) *(community: [claudegel/sinope-zha](https://github.com/claudegel/sinope-zha), [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/sinope.ts))*.
- **TH1400ZB / TH1500ZB** — low-voltage / pulse-output. **No G2** either, per current references *(community: [claudegel/sinope-zha](https://github.com/claudegel/sinope-zha), [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/sinope.ts))*.

Practical note: G2-specific backlight logic is dead code on TH1300/TH1320/TH1400 (no `-G2` model string exists there) and needed on TH1123/TH1124 *(inferred: no `-G2` model exists for those lines in the references above)*.

- **What each G2 backlight value (`0x0201`/`0x0402`, manufacturer `0x119C`) does on the screen** *(probed 2.5.3.161, C-7, one TH1123ZB-G2)*:

  | Value | Room lit | Button press, room lit | Room dark | Button press, room dark |
  |---|---|---|---|---|
  | 0 | dim | turns bright | dim | no change |
  | 1 | bright | no change | dim | no change |
  | 2 | bright | not recorded | off | turns on, dim |

  *(probed 2.5.3.161, C-7, one TH1123ZB-G2 `119C-0034-00010400`, each value set and the screen watched with the room lit and dark)*

  - A first-generation TH1124ZB never dims: at 1 the screen stays at full brightness, at 0 it is off until a button press turns it on at full brightness *(probed 2.5.3.161, C-7, TH1124ZB units, the screen watched)*.
  - So on the G2, 1 and 2 both follow the room's light, and no value makes the screen bright in the dark, even on a press *(inferred: from the table)*.
  - Neviweb calls two modes "Always on" ("its intensity adjusts according to the ambient light") and "On request" on the TH1123ZB / TH1124ZB; the page names neither the G2 nor a third mode *(spec: [Sinopé support, Configure your thermostat](https://support.sinopetech.com/en/neviweb/2.1.1.2.1/), read 2026-12-26)*. They match values 1 and 0 *(inferred: from the behaviour above)*.
  - Other implementations name 0/1/2 on demand/always on/bedroom (claudegel) and on demand/off/sensing (Z2M). sacua's driver used 2 for off and 0 for adaptive until its fix of 2026-09-20 *(community: [sacua/SinopeDriverHubitat `2589409`](https://github.com/sacua/SinopeDriverHubitat/commit/2589409ecd5c78140fb2196239ff03529cd1ff83), [claudegel/sinope-zha](https://github.com/claudegel/sinope-zha) at `7902729`, [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/72398c3/src/devices/sinope.ts))*.
  - A read without the manufacturer code answers UNSUPPORTED_ATTRIBUTE *(probed 2.5.3.161, C-7, one TH1123ZB-G2)*.

**Read the electrical scale from the device; it differs by model.** Electrical Measurement `0x0600`–`0x0605` (voltage, current and power multiplier and divisor) read 1/1 for voltage on an RM3250ZB and an RM3500ZB, and 1/10 on a TH1123ZB-G2 and a TH1124ZB; current is 1/1000 (mA) and power 1/1 (W) on all four *(probed 2.5.2.139, C-7: RM3250ZB `119C-000C-01030202`, RM3500ZB `119C-002F-00020300`, TH1123ZB-G2 `119C-0034-00010400`, TH1124ZB application `40`)*. A fixed divisor of 10 shows these load controllers at a tenth of their voltage *(inferred: from the divisor read)*.

- **TH112xZB RMS voltage `0x0B04`/`0x0505` does not track the line.** Ten TH1123ZB-G2 and TH1124ZB units read hourly for a week returned, each, the same value to 0.1 V on every read, heating or idle; one TH1124ZB returned the value it had a month earlier. Current `0x0508` and active power `0x050B` change with the load on the same devices *(probed 2.5.2.139, C-7, `/zigbeeLogsocket` read responses compared with the stored attribute and with the load controllers' voltage events)*.
  - Over two hours on the same supply, an RM3250ZB and an RM3500ZB read 245–252 V (1 V resolution) and moved by up to 4 V between 10-minute reads, while the thermostats stayed at 241.7–244.7 V.

On a second hub, a TH1124ZB returned 243.4 V, the value it held five months earlier, and a TH1123ZB-G2 returned 243.6 V against 243.8 V eighteen months earlier, while an RM3500ZB on the same supply reported 250 V *(probed 2.5.2.139, C-7, `/zigbeeLogsocket` read responses to a `refresh()`)*.

A periodic voltage read on these models costs a radio round trip for no new information *(inferred: from the unchanged values)*.

- **TH112xZB power and current are computed from the highest power delivered, not measured.** While heating, a TH1124ZB with `0x050D` = 804 W reported active power `0x050B` only as 112, 120 and 128 W, and a TH1123ZB-G2 with 1268 W only as 101, 114, 126 and 139 W: each value is `0x050D` × an integer percent (14–16 %, 8–11 %), rounded down *(probed 2.5.2.139, C-7, `/zigbeeLogsocket`, 14 min of reports and one read)*.
  - RMS current `0x0508` read 492 mA and 470 mA, which is that power divided by the stored voltage, rounded down to the mA. Energy `0x0702` rose 10 Wh in 5 min on each, about 120 W, the average of the power values. The TH1124ZB's PI heating demand `0x0201`/`0x0008` read 15 %, inside its range; the TH1123ZB-G2's read 20 %, outside it.

A power report every 10–30 s at a 5 W reportable change is these one-percent steps, not a change in the load *(inferred: from the step sizes)*.

**Electrical Measurement on Sinopé thermostats, by model.** Sixteen thermostats on two hubs, read through Discover Attributes, Read Attributes and Read Reporting Configuration on `0x0B04`; the same model ran the same image on both hubs:

| | TH1123ZB-G2 (8 units) | TH1124ZB (6 units) | TH1320ZB-04 (2 units) |
|---|---|---|---|
| Image (`firmwareMT`) | `119C-0034-00010400` | `119C-1126-02450200` | `119C-0045-00000501` |
| Basic `0x0001` / `0x0006` / `0x4000` | 14 / `202431` / `1305` | 69 / `20240327` / `2261` | 5 / `20230822` / `1251` |
| `0x0B04` attributes | `0000 0505 0508 050A 050B 050D 0600–0605 FFFD` | the G2's and `0551` | `0000 0505 0508 050B 050D 050F 0551 0600–0605 FFFD` |
| Voltage scale `0x0600`/`0x0601` | 1/10 | 1/10 | 1/1 |
| Current scale `0x0602`/`0x0603` | 1/1000 | 1/1000 | 1/100 |
| RMS voltage `0x0505` | 241.7–244.7 V, a fixed value per unit | 242.3–244.7 V, a fixed value per unit | 240 V on both |
| Reporting on `0x0505`, `0x0508`, `0x050B` (3 G2, 1 TH1124ZB, 2 TH1320ZB read) | `NOT_FOUND` | min 5 s, max 64800 s, change 0 | min 5 s, max 64800 s, change 0 |

*(probed 2.5.2.139, C-7, two hubs, Read and Discover responses decoded from `/zigbeeLogsocket`)*

- Ten units read hourly for nine days returned the voltage they had on the first day, to 0.1 V, while an RM3250ZB and an RM3500ZB on the same supply read 242–250 V over one night. The TH1124ZB and TH1320ZB hold a voltage report entry with reportable change 0, and sent no voltage report in 40 min of capture *(probed 2.5.2.139, C-7, `/zigbeeLogsocket`)*. The thermostats hold a stored voltage and do not measure the line *(inferred: unchanged reads and no reports, against moving load-controller voltage)*.
- A TH1123ZB-G2 answered `READ_ONLY` (`0x88`) to a Write Attributes of `0x0505` (uint16, the value it had just returned), so the stored voltage cannot be set over standard ZCL *(probed 2.5.2.139, C-7, one write)*.
- **RMS current `0x0508` equals active power `0x050B` divided by the stored voltage: on a G2, 1326 W with 5440 mA and 457 W with 1880 mA (to 10 mA).** `0x050A` (RMS current max) equals `0x050D` (highest power) divided by the same voltage: 1895 W and 7780 mA, 1054 W and 4330 mA, 1065 W and 4380 mA *(probed 2.5.2.139, C-7, one read per unit)*.
  - On a TH1320ZB, 288 W read with 120 (1.20 A at 1/100) and 264 W with 110: each power is the current times 240 V *(probed 2.5.2.139, C-7)*.
  - Unlike the G2 and TH1124ZB, a heating TH1320ZB's `0x050B` read 288 W with `0x050D` at 312 W, so its power is not the highest power times a duty step *(probed 2.5.2.139, C-7, one read)*.
    - Whether that current is measured was not tested.
- **A TH1320ZB-04 gives its load full power or none: the relay runs a 15-minute cycle, and PI heating demand `0x0201`/`0x0008` is the share of the cycle, not of the power.** Its relay closed for about 11 min and opened for about 4, and demand read about 68 % while closed and 0 % while open *(probed 2.5.3.151–2.5.3.161, C-8 Pro, a few of the hours on a C-7, `/zigbeeLogsocket`, two units, about 200 h each)*.
  - Demand × highest power is therefore wrong at every moment, and 24–32 % under the `0x0702` energy counter over those hours. While the relay was closed the counter averaged 263 W and 288 W, the values `0x050B` read *(probed 2.5.3.151–2.5.3.161, C-8 Pro, the same recordings)*.
  - It accepts Configure Reporting for `0x050B`: with 30 s / 600 s / 100 W it reported 264 W and 0 W 10 s after the demand report of each switch. With the entry it had (5 s / 64800 s / change 0) it reported every 18 h only *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, one unit, one switch each way)*.
  - The cycle length `0x0201`/`0x0401` reads 900 s, and a write of 15 s is answered `INVALID_VALUE` (`0x87`) *(probed 2.5.3.161, C-8 Pro, one unit)*. The TH1300ZB has a 15-minute cycle too *(spec: [Sinopé submittal sheet](https://support.sinopetech.com/wp-content/uploads/2026/04/Submittal-Data-Sheet-TH1300ZB-A.pdf))*.
- `0x0551` (uint32, not in the ZCL Electrical Measurement set) reads within 0.1 kWh of the `0x0702` energy counter, in Wh, on a TH1124ZB and a TH1320ZB *(probed 2.5.2.139, C-7, one read each, compared with the driver's energy attribute)*.
- The 5 s / 64800 s / change-0 entries match neither installed driver: both configure `0x0505` with type `0x29` and 30/600/1, while the attribute is uint16 `0x21` *(probed 2.5.2.139, C-7, Read Reporting Configuration and Discover Attributes)*. The entries were set by something other than these drivers *(inferred: from both drivers' `configure()` code)*. A G2's `NOT_FOUND` means no entry, so it sends electrical reports only for the entries a driver sets *(inferred: from the ZCL Read Reporting Configuration status)*.
- A TH1124ZB answered `INSUFFICIENT_SPACE` (`0x89`) for `0x0005` and `0x4000` in one read of Basic `0x0001`–`0x0006` and `0x4000`; the attributes before them came back, and `0x4000` alone with three others read `2261`. Its model string is `TH1124ZB` padded with NUL bytes to 32 characters *(probed 2.5.2.139, C-7, two reads and the device's model data)*. Read the model attribute on its own, or a few attributes at a time *(inferred: the reply outgrew the frame)*.

**Thermostat firmware identity: what the device reports and what the hub stores.** The OTA request, the Basic cluster and the hub's device data each give part of it, and Neviweb's version string is none of them directly *(probed 2.5.3.152–2.5.3.158, C-7 and C-8 Pro, the TH1124ZB and TH1123ZB-G2 below)*.

- **A TH1124ZB asks for a firmware image every 4 h.** Its OTA Query Next Image Request carries manufacturer `0x119C`, image type `0x1126` and file version `0x02450200`, with field control `0x00`, so no hardware version *(probed 2.5.3.152–2.5.3.158, C-7 and C-8 Pro, six TH1124ZB, `/zigbeeLogsocket` over 3 to 4 days)*.
- **The TH1124ZB's Basic cluster gives the rest.** ApplicationVersion `0x0001` reads 69 (`0x45`), HWVersion `0x0003` reads 3, and SWBuildID `0x4000` reads `"2261"` *(probed 2.5.3.158, C-8 Pro, one TH1124ZB, Read Attributes)*.
- **The hub's `firmwareMT` data is `<manufacturer>-<image type>-<file version>` from the OTA request** *(probed 2.5.3.152–2.5.3.158, device data against the OTA requests above)*.
- **Its `firmwareNumber` data (and, on a TH1124ZB, `firmwareVersion`) is the SWBuildID** *(probed 2.5.3.158, one TH1124ZB, device data against its Read Attributes)*.
- **On a TH1124ZB, the `softwareBuild` data (`02400203`) matches neither the SWBuildID nor the file version** *(probed 2.5.3.152–2.5.3.158, six TH1124ZB, device data)*.
- **A TH1123ZB-G2 reports image type `0x0034` and file version `0x00010400`.** Its ApplicationVersion data is `09` and its `firmwareNumber` is 1305 *(probed 2.5.3.152–2.5.3.158, eight TH1123ZB-G2, device data)*.
- **Neviweb's version for the G2 is the file version's top three bytes.** `0x00010400` gives 0.1.4, the version a community list of Neviweb firmware gives for the TH1123ZB-G2 *(community: [claudegel/sinope-zha `firmware version.md`](https://github.com/claudegel/sinope-zha/blob/master/firmware%20version.md), read 2026-12-23)*.
  - That reading is ours: the list doesn't give file versions *(inferred: the bytes match the list's version)*.
  - The same reading doesn't work for the TH1124ZB, where it gives 2.69.2 against the list's 0.6.9. Its ApplicationVersion 69 may be what Neviweb shows as 0.6.9 *(inferred: 0x45 is both the ApplicationVersion and the file version's second byte, not checked against Neviweb)*.

**What each device accepts in Configure Reporting** (the devices above and one SW2500ZB):

- Device Temperature `0x0002`/`0x0000`: an RM3250ZB and an SW2500ZB answer `0x8C` (UNREPORTABLE_ATTRIBUTE), so the value changes only when read. An RM3500ZB accepts it, and with minimum interval 0 and no reportable change it then reported every 0.5 s, the same value each time; minimum 60 s with change 1 stopped it. *(probed 2.5.2.139, C-7, `/zigbeeLogsocket`)*
- Thermostat UI `0x0204` (display mode, keypad lockout): a TH1124ZB answers `0x8C`; a TH1123ZB-G2 accepts both. *(probed 2.5.2.139, C-7, `/zigbeeLogsocket`)*
- Keypad lockout, manufacturer copy `0xFF01`/`0x0002` (code `0x119C`): a TH1124ZB and a TH1320ZB-04 answer `0x8C` to Read Reporting Configuration, for this attribute and for `0x0204`/`0x0001`, so neither copy reports a lock change on them. *(probed 2.5.3.161, C-8 Pro, one device of each model)*
- System mode `0x0201`/`0x001C`: TH1123ZB-G2, TH1124ZB and TH1320ZB-04 accept it (type `0x30`, 1 s to 3600 s). *(probed 2.5.3.161, C-8 Pro, six thermostats, `/zigbeeLogsocket`)*
  - A G2 whose reporting list was full answered `0x89` (INSUFFICIENT_SPACE) to it. *(probed 2.5.3.152, C-7, one device, `/zigbeeLogsocket`)*
  - Read Reporting Configuration on a G2 without this entry returned exactly eight others, one of them set by an earlier driver. *(probed 2.5.3.161, C-7, one device)*
  - On that unit no Configure Reporting request freed an entry. Maximum interval `0xFFFF` was accepted and the entry stayed, with that maximum. Minimum `0xFFFF` with maximum `0` was accepted and set 1 s / 65534 s, for `0x0204`/`0x0000` and for `0x0B04`/`0x050D` (reportable change 1). Unbinding `0x0B04` and `0x0204` from the hub left their entries in place. After each, `0x0201`/`0x001C` was still refused with `0x89`. *(probed 2.5.3.161, C-7, one device)*
  - Maximum interval `0xFFFF` is the only release the ZCL defines, and it doesn't oblige the device to free the space: the configuration "need not be maintained". Basic cluster Reset to Factory Defaults leaves persistent data alone. *(spec: ZCL 07-5123 rev 8, 2.5.7.1.6 and 3.2.2.3.1)*
  - A factory reset and a new join cleared the list on that unit: the two entries left by earlier drivers then answered `0x8B` (NOT_FOUND), and `0x0201`/`0x001C` was accepted and read back as 1 s / 3600 s. *(probed 2.5.3.161, C-7, one device, Read Reporting Configuration)*
  - Two Zigbee2MQTT users cleared a full list on G2 thermostats with a factory reset and a new join. *(community: [zigbee-herdsman-converters PR 11527](https://github.com/Koenkk/zigbee-herdsman-converters/pull/11527))*
  - A TH1124ZB reported `00` as soon as the hub turned it off. On the unit, a short up-arrow press while off only showed the off setting; a long press that raised the setpoint turned it back to heat, and it reported `04`. *(probed 2.5.3.161, C-8 Pro, one device, `/zigbeeLogsocket` and event history)*
  - Setting the lowest setpoint, 5 °C, at the unit does not change the mode. *(probed 2.5.3.161, C-8 Pro, one TH1124ZB, `/zigbeeLogsocket`)*
- A TH1123ZB-G2 answers Read Reporting Configuration with `0x8B` (NOT_FOUND) for any attribute not configured, reportable or not, so on that model the read doesn't show what can report. *(probed 2.5.3.161, C-8 Pro, one device, six attributes)*
- RMS voltage `0x0B04`/`0x0505`: a TH1123ZB-G2 answers `0x8D` (INVALID_DATA_TYPE) to type `0x29` (int16); the attribute is uint16 (`0x21`). *(probed 2.5.2.139, C-7, `/zigbeeLogsocket`)*
- A TH1123ZB-G2 with seven entries configured answered `0x89` (INSUFFICIENT_SPACE) to an eighth *(probed 2.5.2.139, C-7, `/zigbeeLogsocket`)*. Z2M notes the G2 holds at most 8 reporting entries *(community: [zigbee-herdsman-converters `sinope.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/72398c3/src/devices/sinope.ts), TH1123ZB-G2 `configure`)*. That device also sent active-power reports that none of the drivers it ran configure, so entries set earlier stay on the device and count against the limit *(inferred: from the unsolicited `0x050B` reports)*.
- A TH1123ZB-G2 answers `0x86` (UNSUPPORTED_ATTRIBUTE) to a read of ConnectedLoad `0xFF01`/`0x0119`; a TH1124ZB returns it. *(probed 2.5.2.139, C-7, `/zigbeeLogsocket`)*

- **After a hub radio outage a Sinopé device can keep reporting yet ignore every hub command until power-cycled.** *(probed 2.5.2.135, C-7, one device, one occurrence)*
  - After a Zigbee radio outage of about 47 h, ended by a hub reboot, one Sinopé dimmer kept sending reports of physical use but ignored every ZCL command and ZDO Mgmt_Lqi_req from the hub, with no error logged and the command call returning success.
  - The mesh was fine: the coordinator listed it as a neighbor at LQI 254, five routers had active routes to it, and a same-model dimmer answered at once. Cutting its power for about 10 s fixed it immediately.

**DM2500ZB and SW2500ZB report `data.manufacturer` and `data.model` padded with NUL characters.** `.strip()` does not remove them; strip `\x00` explicitly before comparing or displaying, or equality matches miss these devices *(probed firmware not recorded, DM2500ZB and SW2500ZB device data)*.

## Stelpro Allia (HT402)

The Allia (model `HT402`, manufacturer string `Stello`) keeps its outdoor temperature, power and
energy on the standard Thermostat cluster 0x0201 at attribute ids 0x4001 (int16, hundredths of
°C), 0x4008 (uint32, W) and 0x4009 (uint32, Wh). They are not manufacturer-specific: read without
`mfgCode`, each answers in a plain Read Attributes Response (frame control 0x08, no manufacturer
bit) with status 0x00 and the types above, and a 0x4001 value the hub wrote reads back unchanged,
so the driver's reads, writes and reporting setup need no manufacturer code. Whether
`configureReporting` on 0x4008/0x4009 is accepted was not checked; the device reported 0 W at the
time, so no report was expected *(probed 2.5.2.134, one HT402, frames from `/zigbeeLogsocket` during `refresh()`)*.

**An Allia asks the hub for the outdoor temperature when the value written to `0x4001` gets old.** *(probed 2.5.3.155, C-7, four HT402, `/zigbeeLogsocket` beside the device event history)*

- The request is Read Attributes for Temperature Measurement `0x0402`/`0x0000`, two copies milliseconds apart, 239 to 240 minutes after the last write. *(probed 2.5.3.155, C-7, four HT402, `/zigbeeLogsocket`)*
- Three gaps of over 4 hours between writes each drew it from all four thermostats. One thermostat also asked about 13 s after a setpoint change. *(probed 2.5.3.155, C-7, four HT402, `/zigbeeLogsocket`)*
- Writing `0x4001` again within 4 hours should avoid the request. *(inferred: from that timing)*
- On the SMT402, a related Stelpro model, the outdoor display clears after 4 hours without an update. *(community: [Zigbee2MQTT SMT402](https://www.zigbee2mqtt.io/devices/SMT402.html))*

## Stelpro Orléans (ST218)

A Stelpro Orléans convector (model `ST218`) in off mode reports `heatingSetpoint` 5.0 °C *(probed firmware not recorded, ST218 units, device attribute values)*. It reads as a freeze-protection floor, not a lost or wrong setpoint, so check `thermostatMode` before treating 5 °C as a fault. The [installation manual](https://www.stelpro.com/wp-content/uploads/produits/documents/INS/INS_SOR_EN.pdf) does not mention it *(inferred from the value appearing only in off mode)*.

**The reported heating demand can freeze when the setpoint goes below the room temperature.** *(probed 2.5.3.161, two ST218 with application versions 6A and 6D, five days of `/zigbeeLogsocket`)*

- `0x0201`/`0x0008` then repeats its last value about every 15 minutes instead of 0: 38 % for almost 4 hours while the room cooled from 18 to about 15 °C. It does not happen every time. *(probed 2.5.3.161, two ST218 with application versions 6A and 6D, five days of `/zigbeeLogsocket`)*
- A setpoint raised above the room temperature brings a new demand report, usually within 2 seconds, 11 at most. *(probed 2.5.3.161, two ST218 with application versions 6A and 6D, five days of `/zigbeeLogsocket`)*

## IKEA window blinds

A PRAKTLYSING cellular blind (firmware `24040013`) lists only 0x0000, 0x0007, 0x0008, 0x0010–0x0013,
0x0017 and 0xFFFD on the Window Covering cluster 0x0102 in a Discover Attributes response, with no
manufacturer-specific ones. It reads WindowCoveringType 0x00 (roller shade), ConfigStatus 0x03,
InstalledOpenLimitLift 0x0000, InstalledClosedLimitLift 0xFFFF, the tilt limits the same, and Mode
0x00. A write to either installed lift limit answers 0x88 READ_ONLY, so the travel range cannot be
narrowed over Zigbee in normal mode; Mode accepts a write (0x00 written back, status 0x00). Whether
the limits become writable with Mode's calibration bit set was not tested
*(probed 2.5.2.139, C-7, one blind, temporary driver commands)*.

With lift reporting configured at a 2 s minimum interval and a change of 1, the blind reports about
every 2 s while it moves, in steps of about 6%, so it travels about 3% a second. A Go To Lift
Percentage sent while the blind runs on an Up/Open command from a bound remote replaces that move's
target: sent on reports at lift 17 and 20 it stopped two blinds at lift 2, while sent on reports at
lift 8 and 9 one blind stopped at 2 and the other reached 0 first *(probed 2.5.2.139, C-7, two PRAKTLYSING blinds)*.

### Firmware build and battery scale

The device data value `firmwareMT` is manufacturer, image type and file version in hex: a PRAKTLYSING
blind's OTA Query Next Image request carried manufacturer 0x117C, image type 0x1187 and file version
0x24040013, and its `firmwareMT` was `117C-1187-24040013` *(probed 2.5.3.158, C-8 Pro, one blind, `/zigbeeLogsocket` frame)*.
IKEA's file version spells its dotted version in hex digits, two, two and four: `24040013` is 24.4.13.
On other IKEA devices `softwareBuild` holds the dotted form and `firmwareMT` ends in the same version
(INSPELNING `2.4.45` / `02040045`, BADRING `1.0.7` / `01000007`, VALLHORN `1.0.64` / `01000064`)
*(probed 2.5.3.152 and 2.5.3.155, C-7, device data of 72 Zigbee devices on two hubs)*. On the blinds
`softwareBuild` held the 8-digit form `24040013`, while a TREDANSEN and a PRAKTLYSING blind answer a
read of Basic attribute 0x4000 with the text `24.4.13` *(probed 2.5.3.158, C-8 Pro, two blinds, `/zigbeeLogsocket` frames and device data)*.

On 24.4.13 the blind reports BatteryPercentageRemaining (0x0001/0x0021) in ZCL half-percent steps: it
sent raw 196 *(probed 2.5.3.158, C-8 Pro, TREDANSEN, `/zigbeeLogsocket` frames)*. Firmware 23079631
sent 0–100 *(inferred: from the driver change that added the 23079631 check, made for blinds on that firmware, with no readings kept)*.
Zigbee2MQTT puts the TREDANSEN cut-over from 0–100 to 0–200 at 24.4.13
*(community: [zigbee-herdsman-converters `src/lib/ikea.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/lib/ikea.ts))*.

## IKEA TRADFRI LED drivers

**TRADFRI Driver 10W and 30W on firmware 1.0.4 (`117C-4109-01000004`) act as concentrators.** Each broadcasts a many-to-one Route Request about every 61 s, which the other routers relay. Three of them made 13 % of the frames and about 20 % of the Zigbee airtime on a mesh of about 105 devices, where all Zigbee traffic together filled 2.7 % of the time *(probed 2.5.3.161, C-8 Pro, over-the-air capture of one mesh, 10 h, one 10W and two 30W)*.

- Two Zigbee2MQTT users report it: one names the frames ([issue 21951](https://github.com/Koenkk/zigbee2mqtt/issues/21951)), another sees an ICPSHC24-10EU-IL-2 on 1.0.4 transmit every 60 s ([issue 24431](https://github.com/Koenkk/zigbee2mqtt/issues/24431)) *(community: [21951](https://github.com/Koenkk/zigbee2mqtt/issues/21951) and [24431](https://github.com/Koenkk/zigbee2mqtt/issues/24431), no capture shown)*.
- The older ICPSHC24-10EU-IL-1 did not do it, on 1.2.245 or 2.3.086 *(community: [issue 24431](https://github.com/Koenkk/zigbee2mqtt/issues/24431))*.
- 1.0.4 is the newest image for type `0x4109` in IKEA's firmware feed, read 2026-12-25 *(community: [IKEA's firmware feed](https://fw.ota.homesmart.ikea.com/DIRIGERA/version_info.json))*. Neither thread gives a setting or fix that stops the broadcasts *(community: [21951](https://github.com/Koenkk/zigbee2mqtt/issues/21951) and [24431](https://github.com/Koenkk/zigbee2mqtt/issues/24431))*.
- Harm is not shown: one user blamed the drivers for an unstable mesh of about 80 devices and removed them, another saw no slowdown *(community: [issue 21951](https://github.com/Koenkk/zigbee2mqtt/issues/21951))*.

## Fujitsu / Ayla (FGLair)

Fujitsu HVAC units on the Ayla cloud use two different temperature representations:

- **Sensor readings** (`display_temperature`, `outdoor_temperature`) are **(°C + 50) × 100**: `celsius = raw / 100 - 50`. E.g. `5000` → 0 °C, `7000` → 20 °C *(community: [pyfujitsugeneral `splitAC.py`](https://github.com/bigmoby/pyfujitsugeneral/blob/master/pyfujitsugeneral/splitAC.py), [ayla-iot-unofficial `fujitsu_consts.py`](https://github.com/rewardone/ayla-iot-unofficial/blob/main/src/ayla_iot_unofficial/fujitsu_consts.py))*.
  - Outdoors, 1,185 hourly means against weather-model temperatures from -12 to 19 °C gave 94 raw units per °C and about 5,165 at 0 °C; the sensor reads 0 to 6 °C above the weather, most in the coldest hours *(reported: InfluxDB history of one ASUG15LZTD, 2026-10-22 to 2027-01-01)*.
  - Indoors the scale was not checked against a reference on its own. The readings move in steps of 25, a quarter of a degree *(reported: InfluxDB history of one ASUG15LZTD, October 2026)*.
  - Hundredths of °F, which this page gave before, is wrong: it agrees near 22 °C and reads 10 °C at freezing *(inferred: the two formulas and the outdoor comparison above)*.
- **Outdoor raw `0` means not measured** *(community: [pyfujitsugeneral `splitAC.py`](https://github.com/bigmoby/pyfujitsugeneral/blob/master/pyfujitsugeneral/splitAC.py))*.
- **Setpoint** (`adjust_temperature`) — **tenths of °C**, regardless of the unit's display
  setting: `celsius = raw / 10` (0.5 °C step). E.g. `180` → 18.0 °C *(reported: raw cloud values against the unit's setpoint, one unit, 2026-05-18)*.

Write quirks of the cloud path, seen on an ASUG15LZTD with an AP-WF1E module *(probed firmware not recorded, one unit, vendor cloud API)*:

- **Setpoints must be multiples of 0.5 °C.** `adjust_temperature` is in tenths of °C (`220`, `225`, `230`). A finer value, such as `228` from a converted 73 °F, is accepted by the cloud with `200 OK` and queued, the unit rejects it, and the unit's cloud queue then ignores later setpoint writes from every source, including the vendor app's cloud path. Snap to 0.5 °C before scaling *(probed firmware not recorded, one ASUG15LZTD, vendor cloud API)*.
- **Never write a wake or refresh property (`refresh`, `get_prop`) before a full properties GET.** A write before every poll fed the same queue and eventually jammed setpoint writes. A plain GET of the properties needs no wake, and mode, setpoint and fan changes reach the cloud within seconds without one *(probed firmware not recorded, one ASUG15LZTD, vendor cloud API)*.
- **Sensed temperatures go stale without a wake.** Without one, `display_temperature` and `outdoor_temperature` refresh in the cloud about once a day. A `refresh` = 1 write every 15 minutes, independent of the poll rate, caused no jam; shorter cadences were not proven *(probed firmware not recorded, one ASUG15LZTD, vendor cloud API)*.
- **A jammed unit presents as** `adjust_temperature` stuck and ignoring fresh writes while `display_temperature` keeps updating; the vendor app also cannot change the setpoint over the cloud, though it still works on the LAN, which bypasses the cloud; the IR remote always works. Stopping writes for a few minutes drains the queue without re-registering the unit *(probed firmware not recorded, one ASUG15LZTD, vendor cloud API)*.

- **Each property carries `data_updated_at`, and the unit moves it when it re-posts an unchanged value.** `display_temperature` stayed at the same value across two wakes and its `data_updated_at` advanced at each; every properties GET between wakes returned the same value with the same time *(probed 2.5.3.133, one ASUG15LZTD, vendor cloud API, 2026-11-24)*.
  - On a wake `operation_mode` and `outdoor_temperature` are stamped a few seconds after `display_temperature`, so each property has its own time. So a new `data_updated_at` on a sensed property marks a fresh report from the unit, and an unchanged one a repeat.

- **`op_status` is 0 normally and 16777216 during a defrost** *(community: [pyfujitsugeneral `splitAC.py`](https://github.com/bigmoby/pyfujitsugeneral/blob/master/pyfujitsugeneral/splitAC.py))*.
  - One ASUG15LZTD in heat mode reported 16777216 twice in a December morning, for about 3 and 5 minutes, and 0 otherwise; the unit was not watched during them *(reported: device event history, one ASUG15LZTD, 2026-12-13)*.
- **`data_updated_at` is the text `null`, not a JSON null, on some properties the unit writes**, so check it is a date before comparing times as text *(probed 2.5.3.161, one ASUG15LZTD, vendor cloud API, 2027-01-01)*.
- **65535 stands for a value the unit doesn't have** *(community: [pyfujitsugeneral `const.py`](https://github.com/bigmoby/pyfujitsugeneral/blob/master/pyfujitsugeneral/const.py))*.
- **The cloud refuses valid logins with `401` for some minutes after many in a row** *(community: [fglair_for_homeassistant PR 362](https://github.com/bigmoby/fglair_for_homeassistant/pull/362))*.
- **A property's `direction` says who writes it**: `output` is the unit, `input` is a client, so a client's own `refresh` write moves that property's `data_updated_at` even when the unit no longer answers *(community: [fglair_for_homeassistant PR 369](https://github.com/bigmoby/fglair_for_homeassistant/pull/369))*.

Local LAN mode registration, on the same ASUG15LZTD with an AP-WF1E module, module firmware `E072V01P01L20-1`:

- **The registered `uri` is limited to 24 characters.** `POST /local_reg.json?dsn=<DSN>` with `{"local_reg":{"uri":…,"notify":0,"ip":…,"port":…}}` answers `202` up to 24 characters and `400` from 25 on. `?`, `=` and `&` in the `uri` are accepted within that limit. So a client can't put a 36-character OAuth token in the callback URL. *(probed 2.5.3.124, C-8 Pro, throwaway app and driver)*
- **The unit calls back about 50 ms after each accepted registration** with `POST <uri>/key_exchange.json` (HTTP/1.1, `Content-Type: application/json`) and the body `{"key_exchange":{"ver":1,"random_1":<16 chars>,"time_1":<integer>,"proto":1,"key_id":<integer>}}`. A reply it can't use (an empty `200`) brings the same request again at the next `PUT` registration, every 10 s. *(probed 2.5.3.124, C-8 Pro, throwaway app and driver)*
- **Hub port 39501 receives the callback but can't complete it.** Registered with `port` 39501, the request reaches the `parse()` of the device whose network id is the unit's address in hex. The hub always answers it with an empty `200`, which carries no `random_2`/`time_2`, so the key exchange never completes. *(probed 2.5.3.124, C-8 Pro, throwaway app and driver)*

## Blink (cloud)

- **A standard camera's battery voltage is only in its config.** *(probed 2.5.3.133, C-8 Pro, Blink Manager 1.1.10, 2026-11-21)*
  - `GET https://rest-{tier}.immedia-semi.com/network/{net}/camera/{id}/config` returns `{"camera": [{…, "battery_voltage": 169, "battery_state": "ok", …}]}`; the camera's entry in `GET /api/v3/accounts/{aid}/homescreen` has `battery` (`ok`/`low`) and `signals.battery` (1–3 bars) but no voltage.
  - blinkpy reads the config on every refresh for standard cameras and takes Minis and doorbells from the homescreen *(community: [blinkpy `sync_module.py`](https://github.com/fronzbot/blinkpy/blob/dev/blinkpy/sync_module.py))*.
- **`battery_voltage` is hundredths of a volt per cell** (165 = 1.65 V) *(community: [blinkpy `camera.py`](https://github.com/fronzbot/blinkpy/blob/dev/blinkpy/camera.py))*.
  - On one account's eight two-AA lithium cameras, fresh cells read 169–172 and Blink reported `low` at 126 while still calling 136 `ok` *(probed 2.5.3.133, C-8 Pro, Blink Manager 1.1.10, 2026-11-21)*,
  - so the 1.4–1.8 V lithium datasheet range would put working cameras near 0 % *(spec: [Energizer L91 datasheet](https://data.energizer.com/pdfs/l91.pdf))*.
  - Home Assistant shows only a low-battery binary sensor from `battery`; blinkpy exposes the voltage raw and computes no percentage *(community: [HA `blink/binary_sensor.py`](https://github.com/home-assistant/core/blob/dev/homeassistant/components/blink/binary_sensor.py))*.
- **A working camera's `status` can be `done`, not `online`.** All online cameras on one account have reported `done` since 2026-07-31 *(probed 2.5.3.133, C-8 Pro, 2026-11-21)*; blinkpy maps `done` to online *(community: [blinkpy 5652b99](https://github.com/fronzbot/blinkpy/commit/5652b99))*.

- **A camera's `updated_at` in the homescreen moves when Blink changes the camera's record, not on a schedule.** On five live cameras it advanced several times a day, mostly in steps that are multiples of 15 minutes, together with temperature changes, and stayed still for up to 9 hours overnight *(probed 2.5.3.133, C-7, five cameras, 2026-11-24)*.
  - On a camera with a dead battery it had not moved for four weeks. It shows that a camera reported something new; it does not show that a quiet camera is alive.
  - An offline camera's entry still carries its last `signals` values *(community: [BlinkMonitorProtocol homescreen](https://github.com/MattTW/BlinkMonitorProtocol/blob/master/system/homescreen.md))*.

## Philips Hue

Philips Hue (Signify) motion sensors report their model in `device.data.model` (mfr `Signify
Netherlands B.V.`). The Hubitat driver name is just "Hue Motion Sensor" for all of them and does
**not** distinguish the model, so a driver-name search can't tell them apart — read
`device.data.model` *(probed firmware not recorded, device records read 2026-07-13)*.

- **SML003 = indoor** motion sensor *(community: [zigbee-herdsman-converters `philips.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/philips.ts))*.
- **SML004 = outdoor** motion sensor *(community: [zigbee-herdsman-converters `philips.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/philips.ts))*.

These are **different products, not older/newer revisions of the same model**. (SML001/SML002
are the earlier indoor/outdoor generation.) *(community: [zigbee-herdsman-converters `philips.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/philips.ts))*

## ThirdReality 3RPL01084Z

ThirdReality Presence Sensor R3 / Multi-Function Night Light. Confirmed protocol map:

- **Cluster `0x042E` (=1070, ZCL tvocMeasurement) is a genuine TVOC cluster.** Z2M /
  zigbee-herdsman-converters model it as custom cluster `3r60gRadarSpecialCluster`,
  **manufacturerCode `0x1407`**, which reuses the tvocMeasurement cluster ID and bolts radar
  config on as manufacturer-specific attributes *(community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts))*. Attribute map:
  - `0x0000` = totalVolatileOrganicCompounds (TVOC, ppb)
  - `F001` = tvocSensorCalibration (write-only)
  - `F002` = presenceDetectDistanceLevel (1–6)
  - `F003` = tvocAlertThreshold (ppb, 3000–50000)
  - `F004` = motionDetectSensitivity (0–20)
  - `F005` = presenceDetectSensitivity (0–20)
  - `F006` = presenceHoldTimeLevel (1–4)
  - `F007` = tvocAlertEnable (0–1)
- **Attribute `0x0000` is transmitted as an IEEE-754 float (ZCL data type `0x39`), NOT the
  UINT32 that zigbee-herdsman-converters declares.** A driver following the z-h-c type literally
  will misparse; decode as float. Observed values in the hundreds-to-low-thousands ppb range,
  from both standard (`0x18`) and mfg-`0x1407` reports *(probed firmware not recorded, C-7, one 3RPL01084Z captures, July 2026; community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts))*.
- The device auto-reports F001–F007 roughly every 10 s *(probed firmware not recorded, C-7, one 3RPL01084Z captures, July 2026)*.
- **Legacy Hue/Saturation color works.** `Move to Hue` (single-channel command `0x00`) advances
  CurrentHue (`0x0000`); `Move to Saturation` (command `0x03`) sets CurrentSaturation
  (`0x0001`); CT (`0x0007`) reads back fine *(probed firmware not recorded, C-7, one 3RPL01084Z captures, July 2026)*. The device is also enhanced-hue capable (EnhancedCurrentHue `0x4000`) *(community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts))*, but legacy 8-bit hue is adequate for Hubitat's
  0–100 hue range *(inferred: Hubitat's 0–100 hue scale needs less than 8 bits)*.
- **After a device firmware update (to `1407-D3C3-00000028`, softwareBuild `0x28`) it reports the manufacturer-specific attributes continuously.** F001–F007 and TVOC arrive in manufacturer-`0x1407` Report Attributes at about 4–16 per minute; in a 6.4 h capture 110 of 271 active minutes carried 3 or more, and the rest were gaps of 1–5 minutes. Before the update it reported TVOC on change over the standard path, about once per 42 s *(probed firmware not recorded, one 3RPL01084Z, `/zigbeeLogsocket` captures, device firmware `1407-D3C3-00000028`)*.
- **Configure Reporting on that cluster gets no response, and neither it nor an unbind gave durable silence.** No Configure Reporting Response arrived in 6.4 h *(probed firmware not recorded, one 3RPL01084Z, `/zigbeeLogsocket` captures)*.
  - In a 90 min solo capture in 30 min segments, the untouched baseline averaged 11.6 F00x reports per minute with a natural gap of about 11 minutes, 4.2 per minute after a Configure Reporting without a manufacturer code, and 3.6 per minute after an unbind of the cluster, all still in bursts of 10 or more per minute; TVOC stayed near 2 per minute throughout.
  - The baseline varies too much for the decline to be credited to the commands, and short capture windows can land in a gap and look silent.
- **ThirdReality support said the firmware update did change some reporting mechanisms, but not to this frequency** *(reported: ThirdReality support email)*.
- **Identify cluster `0x0003` accepts writes silently, and IdentifyTime cannot be read**, so a flash cannot be built on Identify *(probed firmware not recorded, one 3RPL01084Z)*.

## ThirdReality 3RSP plugs

Read Reporting Configuration of OnOff (0x0006:0x0000) returned a record of type 0x10 with minimum interval 0 s on both plugs. The maximum interval was 60 s on a 3RSP019BZ and 600 s on a 3RSP02064Z *(probed 2.5.2.139, C-7, one plug of each model)*.

Cluster 0xFF03 takes manufacturer code `0x1233` on Gen2 models (`3RSP02028BZ`, `3RSPE01044BZ`) and `0x1407` on Gen3. A write with the wrong code is refused with Unsupported Attribute *(probed firmware not recorded, driver on a plug of each generation; community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts))*.

Plug firmware history for the Gen1 `3RSP019BZ`, Gen2 `3RSP02028BZ` and E2 `3RSPE01044BZ`, as the vendor's firmware-history page lists it:

| Version | Change |
|---|---|
| 1.01.01 | Cumulative energy no longer corrupted by extreme power values; Hue gateway compatibility |
| 1.00.98 | `StartupOnOff` default changed to `PreviousValue` (`0xFF`); energy reporting threshold 0.001 kWh |
| 1.00.92 | OTA termination fix; private-attribute power-metering clear fix; full-channel join detection |
| 1.00.88 | `AC_PowerFactor` (`0x0510`) reporting added; `clear total power metering` and `countdown` private attributes (`0xFF03`) added; power reports trigger on more than 1 % and more than 1 W |
| 1.00.74 | LED status fix; Zigbee distance optimisation |
| 1.00.71 | Power-restore multi-toggle fix |
| 1.00.65 | Power-factor report fix |
| 1.00.59 | LED status fix |
| 1.00.53 | Startup on/off fix |

*(reported: vendor firmware-history page, link not kept)*

From that page: the device sends power only when it changes by more than 1 % and more than 1 W, so sub-1 W changes are filtered on the device whatever Configure Reporting says, and at 100 W and above the 1 % binds (1000 W needs a change of 10 W). `0x0510` needs firmware 1.00.88 or later, and plugs on 1.00.74 or older never send it. The `0xFF03` private writes (countdowns, clear energy) need 1.00.88 or later *(reported: vendor firmware-history page, link not kept)*.

An older plug is expected to refuse them with an error status in the Write Attributes Response *(inferred: the version that added them)*.

On a 3RSP02028BZ, `countdownToTurnOn` (`0xFF03`/`0x0002`, UINT16 seconds, manufacturer code `0x1233`) is a lasting setting, not a one-shot timer. With 30 written while the relay was on, an Off command opened the relay and the plug closed it again by itself 30 s later. The attribute still read 30, and a second Off with no new write did the same. 0 written back read 0 *(probed 2.5.3.155, C-7, plug firmware 1.01.01, `/zigbeeLogsocket`)*.

The `StartupOnOff` factory default is `PreviousValue` from 1.00.98 *(reported: vendor firmware-history page, link not kept)*.

Seen in a capture: `AC_PowerFactor` is not subject to the power floor and floods at idle, an idle plug sending one report every 10–20 s that alternates between about 0.16 and 0.26 on the factory reporting setup *(probed firmware not recorded, one 3RSP plug, `/zigbeeLogsocket`)*.

A Configure Reporting of `0x0510` (INT8, reportable change 25, that is 0.25) is honored: in a 120 s capture afterwards the idle power-factor frames stopped *(probed firmware not recorded, one 3RSP plug, `/zigbeeLogsocket`)*.

Power factor is undefined near 0 W, so clamp it to 0 on the hub when power is under 1 W *(inferred: the idle stream above)*.

On a 3RSP02064Z with plug firmware 1.00.47, writes to `powerRiseThreshold` (0x0040), `powerDropThreshold` (0x0041) and `meteringOnlyMode` (0x0050) return Success and are discarded: read-back stays 3200 W, 3200 W and 0. Both thresholds ship at 3200 W, so on-change power reporting is off and power follows the maximum interval *(probed firmware not recorded, plug firmware 1.00.47)*.

On a 3RSP02064Z with plug firmware 1.00.63, writes to `powerRiseThreshold` and `powerDropThreshold` are kept: 50 W read back as 50 W, and 3200 W restored read back as 3200 W. After each write the plug also sends a Report Attributes frame for that attribute without the manufacturer code *(probed 2.5.3.133, C-7, plug firmware 1.00.63)*.

Read with manufacturer code `0x1407` after the update: both thresholds 3200 W, `meteringOnlyMode` 0, the two countdowns (`0x0001`, `0x0002`) 0, and LED brightness (Basic `0xFF01`) 2 *(probed 2.5.3.133, C-7, plug firmware 1.00.63)*.

On plug firmware 1.00.63, 10 W written to both thresholds read back as 10 W, and 3200 W written back read 3200 W *(probed 2.5.3.158, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`)*.

On a 3RSP02064Z, `countdownToTurnOn` (`0xFF03`/`0x0002`, manufacturer code `0x1407`) is a lasting setting too: with 10 written while the relay was on, two Off commands in a row each opened the relay for 10 s, with no write between them, and the plug closed it by itself. 0 written back read 0 *(probed 2.5.3.161, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`)*.

LED brightness (Basic `0xFF01`, UINT8, manufacturer code `0x1407`) is writable on plug firmware 1.00.63: 50 returned Success and read back 50, and 2 written back read 2 *(probed 2.5.3.158, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`)*. On 1.00.47 the same write was refused with Unsupported Attribute (`0x86`) *(probed firmware not recorded, plug firmware 1.00.47)*.

On plug firmware 1.00.63, Read Reporting Configuration returns all six records a driver configures, RMS voltage (`0x0B04`/`0x0505`) included, each as written *(probed 2.5.3.158, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`)*. On 1.00.47 the RMS voltage record never answered in three runs *(probed firmware not recorded, plug firmware 1.00.47)*.

On plug firmware 1.00.63, `meteringOnlyMode` 1 is kept (read back 1) and closes the relay at once, with an OnOff report of on. While it is set, an Off command gets a Success default response and the relay stays on. Writing 0 leaves the relay on until the next Off *(probed 2.5.3.158, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`)*.

On plug firmware 1.00.63 a power threshold crossing sends a cluster-specific On/Off command, not a power report *(probed 2.5.3.158, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`, one off/on cycle at each setting)*:

- The command has frame control `0x11`: `0x01` On for a rise, `0x00` Off for a drop, unicast to the hub's endpoint 01 *(probed 2.5.3.158, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`)*.
- Setup: both thresholds 1 W, active power reportable change 1500 W, a 2–5 W load. The cycle sent no active power report, three Off commands after the relay opened, and ten On and Off commands in the 18 s after it closed, as the load settled *(probed 2.5.3.158, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`)*.
- At 3200 W the same cycle sent no command *(probed 2.5.3.158, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`)*.

With the thresholds at 3200 W and a reportable change of 1 W, active power was reported within 4 s of the relay closing and then on each change, at the 10 s minimum interval, so the factory thresholds do not hold back standard power reports *(probed 2.5.3.158, C-8 Pro, plug firmware 1.00.63, `/zigbeeLogsocket`)*.

Gen3 firmware history for the `3RSP02064Z` (US), as the vendor's firmware page lists it; the UK `3RSPU01080Z` has only 1.00.47 there:

| Version | Change |
|---|---|
| 1.00.63 | Over-current protection: the relay opens on excess current, also in metering-only mode or with no hub; a button press or power cycle closes it. Over-current alert on the LEDs. Countdown timer fixed after the button is re-enabled. Metering-only mode improved. Current, voltage and power reported promptly after power returns; current, power and power factor reported as 0 while the output is off |
| 1.00.56 | LED brightness control (0.01–100 %); default LED brightness 2 %, kept across a power cycle; energy reports on join and timer start-up improved |
| 1.00.47 | Firmware version display and scheduled turn-off fixed on the Hue platform |

*(reported: [vendor firmware page](https://www.thirdreality.com/pages/firmware/smart-plug-gen3-uz1))*

The over-current cut-off has no attribute in Zigbee2MQTT or ZHA *(community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts); community: [zha-device-handlers `thirdreality/plug.py`](https://github.com/zigpy/zha-device-handlers/blob/dev/zhaquirks/thirdreality/plug.py))*.

On plug firmware 1.00.65, which that page did not list, the maker's diagnostics hold `0xFF03`/`0x0060`, UINT8, named `disable_overload_protection`: 1 on a 3RSP02064Z, 0 on a 3RSPU01080Z and a 3RSPE02065Z *(reported: review of [zha-device-handlers PR 5302](https://github.com/zigpy/zha-device-handlers/pull/5302))*. A user's 3RSP02064Z refused a write to it with Unsupported Attribute *(reported: review of [zha-device-handlers PR 5302](https://github.com/zigpy/zha-device-handlers/pull/5302), which cites [zigbee-herdsman-converters issue 14080](https://github.com/Koenkk/zigbee-herdsman-converters/issues/14080))*.

Both send LED brightness as UINT8 0–100 on Basic `0xFF01`, so the vendor's 0.01 % range is not reachable over Zigbee there *(community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts); community: [zha-device-handlers `thirdreality/plug.py`](https://github.com/zigpy/zha-device-handlers/blob/dev/zhaquirks/thirdreality/plug.py))*.

## ThirdReality 3RDP01072Z dual plug

Two outlets on endpoints 01 and 02, mfg code `0x1407` on cluster 0xFF03 and on Basic `0xFF01` *(probed 2.5.3.133, C-7, plug firmware 1.00.52)*.

LED brightness is Basic `0xFF01` (UINT8, %) on endpoint 01 with manufacturer code `0x1407`: read with the code it answered 2, read without it the plug answered Unsupported Attribute (`0x86`). A write of 10 with the code read back 10, and 2 written back read 2 *(probed 2.5.3.133, C-7, plug firmware 1.00.52)*.

ZHA and Zigbee2MQTT both send the code, Zigbee2MQTT since [2026-12-29](https://github.com/Koenkk/zigbee-herdsman-converters/commit/4784b53c337c064397ddb9912ce4c1017dd3b883) *(community: [zha-device-handlers `thirdreality/plug.py`](https://github.com/zigpy/zha-device-handlers/blob/dev/zhaquirks/thirdreality/plug.py); community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts))*.

Cluster 0xFF03 on both endpoints holds `countdownToTurnOff` (`0x0001`), `countdownToTurnOn` (`0x0002`) and `meteringOnlyMode` (`0x0050`), all read 0, and `powerRiseThreshold` (`0x0040`) and `powerDropThreshold` (`0x0041`), both read 3200 W. The thresholds are per outlet: 50 W written to endpoint 01's `0x0040` read back 50 W while endpoint 02's stayed 3200 W. No Report Attributes followed the write *(probed 2.5.3.133, C-7, plug firmware 1.00.52)*.

Neither Zigbee2MQTT nor ZHA lists the two thresholds for this model *(community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts); community: [zha-device-handlers `thirdreality/plug.py`](https://github.com/zigpy/zha-device-handlers/blob/dev/zhaquirks/thirdreality/plug.py))*.

A `meteringOnlyMode` write, a threshold crossing and a countdown were not tested *(inferred: not written or exercised in that probe)*.

The maker lists `meteringOnlyMode` as added in 1.00.60 *(reported: [3RDP01072Z changelog](https://github.com/hwzolin/com.thirdreality.app/blob/HEAD/drivers/dual_plug_ZP1/driver.firmware.compose.json))*. So 1.00.52, which answers a read of it, may not act on a write *(inferred: 1.00.47 on the 3RSP02064Z accepted such writes and discarded them)*.

Zigbee2MQTT lists an `overloadProtection` switch for this plug, `0xFF03`/`0x0060`, UINT8 0 or 1, and [removed the same attribute from the 3RSP02064Z as unsupported](https://github.com/Koenkk/zigbee-herdsman-converters/commit/2283fe363e8d0b7258dac97ddace08ddebb26054) *(community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts))*. The probe above did not read it *(inferred: it is not among the attributes listed there)*.

- **It is one switch for the whole plug:** the maker's diagnostics of a 3RDP01072Z and a 3RWP01073Z on plug firmware 1.00.61 hold `0x0060` on endpoint 01 only, reading 1, and `meteringOnlyMode` on both, reading 0 *(reported: diagnostics in [zha-device-handlers PR 5302](https://github.com/zigpy/zha-device-handlers/pull/5302))*.
- **Which value turns the protection on is not settled.** Zigbee2MQTT takes 1 as on, while the maker's diagnostics of the single Gen3 plugs name the attribute `disable_overload_protection` *(reported: review of [zha-device-handlers PR 5302](https://github.com/zigpy/zha-device-handlers/pull/5302))*.

Endpoint 01 of the 3RDP01072Z and the 3RWP01073Z announces in clusters `0000,0003,0004,0005,0006,0702,0B04,FF03` and out cluster `0019`; endpoint 02 has the same in clusters without `0000`, and no out cluster *(reported: diagnostics in [zha-device-handlers PR 5302](https://github.com/zigpy/zha-device-handlers/pull/5302))*.

The wall outlet 3RWP2073Z (PZ21) shares its Zigbee2MQTT definition with the 3RDP01072Z and 3RWP01073Z *(community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts))*.

Firmware history for the 3RDP01072Z (ZP1) and 3RWP01073Z (ZW1), as the vendor's firmware page lists it:

| Version | Change |
|---|---|
| 1.00.52 | LED brightness control 0–100 %, default 2 %; power readings above 2,150 W fixed; state now updates when a bound device switches the plug; a write to an unsupported attribute no longer restarts the plug |
| 1.00.45 | ZW1 only: voltage calibration coefficient corrected |
| 1.00.42 | Reporting interval optimised |
| 1.00.38 | Voltage calibration coefficient fixed |
| 1.00.36 | Energy metering at low power fixed |

*(reported: [vendor firmware page](https://www.thirdreality.com/pages/firmware/smart-dual-plug-zp1))*

Newer firmware, from the changelogs in the maker's Homey app:

- **1.00.60:** metering-only mode, and an overload cut-off. When the current of both outlets together is over 16 A for 2 minutes, or 20 A for 10 seconds, the outlet with the higher current is turned off *(reported: [3RDP01072Z changelog](https://github.com/hwzolin/com.thirdreality.app/blob/HEAD/drivers/dual_plug_ZP1/driver.firmware.compose.json); reported: [wall outlet changelog](https://github.com/hwzolin/com.thirdreality.app/blob/HEAD/drivers/wall_plug_zw1/driver.firmware.compose.json))*.
- **1.00.62:** the overload light effect runs in its own task instead of a timer. It is the only version listed for the 3RWP2073Z *(reported: [3RDP01072Z changelog](https://github.com/hwzolin/com.thirdreality.app/blob/HEAD/drivers/dual_plug_ZP1/driver.firmware.compose.json); reported: [wall outlet changelog](https://github.com/hwzolin/com.thirdreality.app/blob/HEAD/drivers/wall_plug_zw1/driver.firmware.compose.json))*.

Before 1.00.52 a write to an attribute the plug lacks could restart it *(reported: [vendor firmware page](https://www.thirdreality.com/pages/firmware/smart-dual-plug-zp1))*. LED control first appears in 1.00.52, so on older firmware a Basic `0xFF01` write may be such a write *(inferred: from the two release notes)*.

## ThirdReality vibration sensor

ThirdReality vibration sensors (mfr `1233`) emit a flood of `FFF1:0000/0001/0002/0003` Report
Attributes frames whenever the device is shaking (e.g. a dryer or washer cycle) — on the order
of ~1000+ frames per cycle *(reported: [forum topic 160289](https://community.hubitat.com/t/third-reality-vibration-sensor-affecting-zigbee-devices/160289/19), posts 19 and 23, Zigbee log counts; community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts))*.

**The report cadence is device-firmware-decided and NOT tunable from the hub.** Zigbee2MQTT's converter does no `bind()` or `configureReporting()` on FFF1, and the firmware gates streaming on trigger state with no user interval *(community: [zigbee-herdsman-converters `third_reality.ts`](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/third_reality.ts); staff: [mike.maxwell](https://community.hubitat.com/t/third-reality-vibration-sensor-affecting-zigbee-devices/160289/41))*. In one
earlier test the device refused both: an FFF1 unbind answered `NO_ENTRY`, and configureReporting answered
`UNSUPPORTED_ATTRIBUTE` with the manufacturer code and `NOT_SUPPORTED` without it *(probed firmware not recorded, our [forum post](https://community.hubitat.com/t/160289/29))*.

**On 1.00.55 a reporting configuration for X, Y and Z is accepted and stored, but does not slow the reports** (sent without a manufacturer code):

- Before any was sent, `0x0000`–`0x0003` answered Read Reporting Configuration with `NOT_FOUND`; after it, X, Y and Z read back the minimum, maximum and change sent *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, two sensors on 1.00.55)*.
- With a 60 s minimum, a 3600 s maximum and a change of 100, 0 or 1 mg on all three axes, a running dryer still gave a frame every 1.0 s (median) *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, one sensor on 1.00.55)*.
- **No way was found to clear it.** On X, minimum 65535 with maximum 0 (the ZCL "back to default") answered `SUCCESS` but left 60 and 3600 in place and changed only the reportable change; minimum 0 with maximum 65535 was stored as sent, and X was still reported every second *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, one sensor on 1.00.55)*.

The only mitigations are hub-side: (a) accept the burst, (b) ensure the sensor's parent router
isn't also a heavy talker so contention stays local, or (c) replace the device. Do **not**
suggest "tune the reporting interval" or "configure Reportable Change" — there's no lever *(staff: [mike.maxwell](https://community.hubitat.com/t/third-reality-vibration-sensor-affecting-zigbee-devices/160289/41); inferred: from the section above)*.

**`coolDownTime` (`0xFFF1`/`0x0004`, UINT16, 0 to 7200 s) holds the vibrating state after the last movement, on top of about 3 s of the sensor's own** *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, two sensors on 1.00.55)*.

- The clear came 63 s after the last axis frame with 60 written, and 33 s after it with 30 *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, two sensors on 1.00.55)*. With 0, as found on both, the shortest spell is 3 s *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, two sensors on 1.00.55)*.
- Each movement starts it over: at 30, a 16 s pause sent no clear *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, one sensor)*.
- It does not slow the axes, about one frame a second while the sensor moves *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, two sensors on 1.00.55)*.
- It is written and read back without a manufacturer code *(probed 2.5.3.161, C-8 Pro, `/zigbeeLogsocket`, two sensors on 1.00.55)*.
- **It makes one bump last as long as a run.** A rule that waits for 30 s of `active` is set off by a single movement when the cool-down is 27 or more *(inferred: from the 3 s above)*.
- Newer firmware ships with other values: 1 on file version 66, 5 on 70 *(reported: diagnostics in [PR 5460](https://github.com/zigpy/zha-device-handlers/pull/5460) and [PR 6079](https://github.com/zigpy/zha-device-handlers/pull/6079))*.

**Frames of a 3RVS01031Z on file version `0x37` (1.00.55)** *(probed 2.5.3.152–2.5.3.161, C-7 and C-8 Pro, `/zigbeeLogsocket` on three hubs, five sensors, over 40,000 frames)*:

- **Vibration is bit 0 of the IAS zone status**: `0x0011` vibrating, `0x0020` still. The battery and tamper bits were never set, also at 2.5 V *(probed 2.5.3.152–2.5.3.161, C-7 and C-8 Pro, `/zigbeeLogsocket` on three hubs, five sensors)*.
- **`0xFFF1`/`0x0000` says the same**, in a standard report without a manufacturer code: INT16 `1` together with `0x0001`–`0x0003` (X, Y, Z, INT16, mg) in one frame while vibrating, UINT16 `0` alone when still. The two come a few ms apart *(probed 2.5.3.152–2.5.3.161, C-7 and C-8 Pro, `/zigbeeLogsocket` on three hubs, five sensors)*.
- **A change of state is repeated** about 2, 10, 42 and 170 s later, and the state is sent every 10 min. While vibration goes on the axes keep coming, about one frame a second, but the zone status stops after the last repeat: one stretch had 599 s of axes without it *(probed 2.5.3.152–2.5.3.161, C-7 and C-8 Pro, `/zigbeeLogsocket` on three hubs, five sensors)*.
- **A running dryer reads as many short spells**: 3 s at the least, half of them under 9 s on one dryer, with half of the pauses under 1.5 s. A rule that waits for 30 s of `active` can miss a run; joining pauses of up to 30 s cut 891 changes to 95 *(probed 2.5.3.152–2.5.3.161, C-7 and C-8 Pro, `/zigbeeLogsocket` on three hubs, five sensors)*.
- **Battery percentage (half-percent steps) and voltage come about every 5 h** with no reporting configured *(probed 2.5.3.152–2.5.3.161, C-7 and C-8 Pro, `/zigbeeLogsocket` on three hubs, five sensors)*.

**It polls its parent every 15 s, whatever it reports** *(probed 2.5.3.161, C-8 Pro, over-the-air capture of one mesh, 40 h, two sensors)*.

- With the hub as parent, a poll came within 7 s of 61 of 143 reports and within 21 s of all of them *(probed 2.5.3.161, C-8 Pro, over-the-air capture of one mesh, one sensor)*.
- A parent keeps a message for 7.68 s at most *(spec: IEEE 802.15.4, macTransactionPersistenceTime)*. So one command gets through about half the time, and repeats over 18 s cover the interval *(inferred: from the poll interval and that limit)*.
- The 3RWS18BZ leak sensor differs: one on 1.00.58 polled within 1 s of all 31 check-ins seen *(probed 2.5.3.161, C-8 Pro, over-the-air capture of one mesh, one sensor)*.

**The sensitivity (Very High, High, Medium, Low) and the beeper are switches inside the case** *(spec: [ThirdReality user manual](https://tr-common-us-prod.s3.us-west-1.amazonaws.com/product/manual/VibrationSensorQSG.pdf), 1.00.55)*. Newer firmware, not on the maker's release page on 2026-12-26, adds an On/Off cluster (seen on file version 66) and, on 1.00.70, a writable "siren zone ID" (`0xFFF1`/`0x0008`, UINT8) *(reported: [zha-device-handlers PR 6079](https://github.com/zigpy/zha-device-handlers/pull/6079) and its diagnostics file)*.

**At the highest sensitivity, 1.00.55 triggers above 128 mg**, or below it on three interrupts within one second *(reported: [changelog in the maker's Homey app](https://github.com/hwzolin/com.thirdreality.app/blob/HEAD/drivers/vibration/driver.firmware.compose.json))*.

**The battery percentage can stay high on a low cell**: a 1.00.55 sensor showed 100 % at 2.2 V *(reported: a state dump in [Zigbee2MQTT issue 32451](https://github.com/Koenkk/zigbee2mqtt/issues/32451))*. One of the two values may be old *(inferred: the two are reported apart)*.

**The built-in driver does not pass on repeats**: two sensors that checked in every 10 min had a `lastActivity` 19 and 23 h old, the time of their last battery event *(probed 2.5.3.152, C-7, `/zigbeeLogsocket` beside `lastActivity`)*.

**A sensor can keep asking for firmware and never collect the answer.** Two 3RVS01031Z on file version `0x37` (55) repeat OTA Query Next Image Requests, and the hub answers each one *(probed 2.5.3.161, C-8 Pro, over-the-air capture of one mesh, 10 h)*.

- One (battery 100 %) polled its parent router 1,767 times and took the answers, often late *(probed 2.5.3.161, C-8 Pro, over-the-air capture of one mesh, 10 h)*.
- The other (battery 33 %) sent 475 requests, polled 11 times and took 5 answers, so the hub repeated 919 of them and searched for a route 407 times *(probed 2.5.3.161, C-8 Pro, over-the-air capture of one mesh, 10 h)*.
- **Fresh batteries ended it.** The sensor's last reports before the change were 2.5 V (`0x0001:0x0020` = `0x19`) and 33 % (`0x0021` = `0x42`), and it had read 2.5 V for at least 5 days; after it, 3.3 V and 100 % *(probed 2.5.3.161, C-8 Pro, over-the-air capture and Zigbee log, one sensor)*.
  - In the 28 min before, it sent 24 requests and no poll, and the hub repeated 46 answers. In the 13 min after, it polled about every 15 s once settled, and the hub repeated 1 *(probed 2.5.3.161, C-8 Pro, over-the-air capture and Zigbee log, one sensor)*.
  - It still sent a burst of requests every 5 min, so those are not the sign *(probed 2.5.3.161, C-8 Pro, over-the-air capture and Zigbee log, one sensor)*.
  - The change also restarted it, and it moved from a router to the hub as parent, so a stuck state or the old link is not ruled out *(inferred: three things changed at once)*.
- **A sensor that reports but hardly polls may need batteries,** while its reported level still looks usable. Compare the Xfinity sensor below, whose failing cell showed as discovery frames only *(inferred: from one sensor)*. The hub's Zigbee log shows only the repeated requests; the missing polls need a sniffer *(probed 2.5.3.161, C-8 Pro, over-the-air capture and Zigbee log, one sensor)*.
- Version 55 is the newest published, read 2026-12-25 *(community: [Zigbee2MQTT OTA index](https://github.com/Koenkk/zigbee-OTA))*.

## ThirdReality 3RWS18BZ leak sensor

**Firmware 1.00.80 (`0x50`) reports Basic LocationDescription (`0x0000`/`0x0010`) as the text `undefined`**, every 12 h (23:00, 11:00, 23:00) *(probed 2.5.3.155, C-7, one sensor, `/zigbeeLogsocket` and the driver's log)*. A driver that converts every value to a number throws on it *(probed 2.5.3.155, C-7, our driver 0.0.2)*.

**File version 81 has a writable "siren zone ID"**, `0xFF01`/`0x0004`, UINT8, 0 to 255, reading 101 *(reported: [zha-device-handlers PR 6078](https://github.com/zigpy/zha-device-handlers/pull/6078) and its diagnostics)*. Its use is not stated there. Do not confuse it with the vibration sensor's `0xFFF1`/`0x0004` *(inferred: a different cluster)*.

## Linptech / Moes ES1 (Tuya TS0225 presence sensor)

Mains-powered 24 GHz presence sensor and Zigbee router, `_TZ3218_t9ynfz4x`, application version `0x45` *(probed 2.5.3.108, C-8 Pro, one unit)*.

- **It can stop reporting while staying on the network.** For two days one unit sent no IAS zone status, illuminance (`0x0400`) or `E002` reports. It still sent link status, answered a ZDO Mgmt_Lqi_req, and answered writes to `E002:E004` with a Write Attributes Response, status SUCCESS, within 50 ms *(probed 2.5.3.108, C-8 Pro, one unit, one occurrence)*.
  - Users of the `_TZ3218_awarhusb` variant report units that stay online but report no motion until power-cycled *(community: [ES1 driver thread](https://community.hubitat.com/t/release-linptech-moes-24ghz-presence-sensor-es1-ts0225-tz3218-awarhusb-drivers/124288?page=60))*.
- **A sensitivity change did not revive it; a ZDO leave with rejoin did.** Writing motion sensitivity to medium and back to low got SUCCESS responses and no report. A Mgmt_Leave_req with the rejoin flag (`0x80`) got a SUCCESS response; the unit announced itself 1.3 s later on the same network address and sent a zone status report 5 s after that *(probed 2.5.3.108, C-8 Pro, one unit, one occurrence)*.
  - It reported motion and distance again within 6 minutes.
  - A daily sensitivity change, low then back, is reported to prevent the freeze *(community: [ES1 driver thread](https://community.hubitat.com/t/release-linptech-moes-24ghz-presence-sensor-es1-ts0225-tz3218-awarhusb-drivers/124288?page=60))*.
- **A hub restart can trigger it.** Of six freezes between January and October 2026, five began within an hour of a hub restart; one had no restart. Roughly one restart in ten to fifteen froze the unit *(probed firmware not recorded, C-8 Pro, one unit, attribute log and hourly hub statistics January–October 2026)*.
  - A deliberate restart froze it on the first try; while frozen, its binding table and its IAS and `E002` attribute values read the same as when healthy, and a leave with rejoin brought reports back 37 s after the leave *(probed 2.5.3.108, C-8 Pro, one unit, one restart)*.
  - While frozen it also stopped its own Time cluster reads (`0x000A`), so every message it starts stops, and only replies continue *(probed 2.5.3.108, C-8 Pro, one unit, one occurrence)*.
  - Turning the hub's Zigbee radio off for about 6 minutes, with no restart, froze it the same way on the first try *(probed 2.5.3.108, C-8 Pro, one unit, one outage)*,
    - so a few minutes without an answering coordinator is enough. Whether a lost router in its path does the same is untested.
- **A leave with rejoin brought a healthy unit straight back 100 times out of 100.** With the hub closed to joining, 100 Mgmt_Leave_req with the rejoin flag, 3 minutes apart, each got a SUCCESS response within 1 s and a device announce within 2 s on the same network address *(probed 2.5.3.130, C-8 Pro, one unit, direct neighbour of the hub, 100 trials)*.
  - The unit then sent a report or Time read of its own within 2 to 26 s (median 11 s), with no re-pairing.
  - Every leave went to a healthy unit, so rejoining from a frozen state rests on the restart and outage cases above. Other variants such as `_TZ3218_awarhusb` were not tested.
- **Zone status and `E002` reports need no binding.** A working unit's binding table held only `0x0400` (endpoints 1 and 3), `0x0402` and `0x0405` (endpoint 2) to the hub, and its IAS CIE address (`0x0500:0x0010`) read all zeros. It still sent zone status and `E002:E001` reports to the hub every minute, even with no motion *(probed 2.5.3.108, C-8 Pro, one unit)*. Since those stopped during the freeze too, a lost binding does not explain it *(inferred: from the binding table and the freeze above)*.

## Universal Electronics / Visonic URC4460BC0 (Xfinity contact sensor)

Zigbee IAS contact sensor, model `URC4460BC0-X-R`, firmware `10EF-0001-20160921` on every unit seen *(probed firmware not recorded, C-7, 22 sensors)*.

- **The sensor reports low battery itself**, in IAS Zone Status (`0x0500:0x0002`) bit 3 (`0x0008`), which ZCL defines as the battery-low bit *(spec: ZCL, IAS Zone cluster, ZoneStatus attribute)*.
- On 11 of 22 sensors the bit set while battery voltage (`0x0001:0x0020`, 100 mV steps) read 2.5 or 2.6 V, 1 to 21 days after the voltage last changed to that value. None set it while the voltage read 2.7 V or more *(probed firmware not recorded, C-7, 22 sensors, attribute log June to October 2026)*.
- After a battery change the bit cleared within 30 s of the first 3.0 V reading, on 8 sensors over 9 changes. One replacement cell read 3.0 V, then 2.6 V an hour later, and the bit set again with that reading *(probed firmware not recorded, C-7, 22 sensors, attribute log June to October 2026)*.
- **Cells last about four months.** Cells reading 3.0 V in early June reached 2.5 V between mid-September and mid-October; fresh cells commonly fell from 3.0 to 2.8 V within a week, and two fell to 2.6 V within 12 and 25 days *(probed firmware not recorded, C-7, 22 sensors, attribute log June to November 2026)*.
- **A sensor with a failing cell searched for an OTA server once a minute and sent nothing else a driver acts on.** Its cell had read 2.8 V and 18%. Its last check-in and reports came on one evening. The next afternoon it sent 14 Query Next Image Requests in 18 s, then a Match_Desc_req for the OTA cluster (`0x0019`) every 60 s, about 1,800 over 44 h. Its other frames were 88 NWK_addr_req; it sent no check-in, temperature or battery report *(probed 2.5.3.158, C-8 Pro, one sensor, Zigbee log)*.
  - Over the same 44 h, 21 sensors of this model on the same hub each sent about 60 check-ins, temperature and battery reports, and one or two single Query Next Image Requests *(probed 2.5.3.158, C-8 Pro, 21 sensors, Zigbee log)*.
  - Of those frames only the NWK_addr_req reached `parse()`. About 50 Match_Desc_req in 53 min left the driver's `state.lastRx` (set first thing in `parse()`) unchanged, and the next NWK_addr_req moved it. The hub's `lastActivity` for the device stayed at its last report *(probed 2.5.3.158, C-8 Pro, one sensor, driver state beside the Zigbee log)*.
- **Poll Control as found, with the check-in interval set to 1 h:** long poll interval 8 quarter-seconds (the sensor polls its parent every 2 s), short poll interval 2 (0.5 s), fast poll timeout 40 (10 s). A read of these attributes was answered 2.4 s after it was sent *(probed 2.5.3.133, C-7, one sensor)*.
- **Node Descriptor:** logical type End Device, MAC capability `0x80` (allocate address only: battery powered, receiver off when idle), manufacturer code `10EF`, maximum buffer size 82, server mask `0x0000`. A server mask of 0 puts the stack compliance revision (bits 9–15) at 0, so the stack predates Zigbee PRO R21 (Zigbee 3.0) *(probed 2.5.3.133, C-7, one sensor; spec: Zigbee Specification (05-3474-22), 2.3.2.3.10)*.
- **The sensor checks in hourly with a Poll Control Check-in** (`0x0020` command `0x00`, frame control `09`, so it asks for a Default Response) at a fixed minute past the hour. It reaches a driver's `parse()` as a cluster-specific `catchall` with command `00` and makes no event *(probed 2.5.3.133, C-7, 22 sensors, Zigbee log)*.
- **Nothing answered the check-in before a driver did:** six check-ins drew no Default Response. A driver's Check-in Response (`he cmd … 0x0020 0x00 {000000}` or `{010000}`) drew one Default Response with status `00`, 0.5–0.6 s after the check-in *(probed 2.5.3.133, C-7, Zigbee log of 8 sensors)*.
  - Set Long Poll Interval (`0x02`, uint32 LE) and Fast Poll Stop (`0x01`) were accepted the same way, and a whole configuration plus reads finished 5 s after the check-in.
  - A reply sent without asking for a Default Response would not show this way, so a platform reply of that kind is not ruled out *(inferred: from the frame control bits)*.
- **A configuration sent outside a fast-poll window can be lost in part.** Sent as a burst of about 12 commands while two sensors polled every 2 s, it drew repeated responses and none for Set Long Poll Interval, and a read afterwards still showed the long poll at 8; the same burst sent inside a check-in's fast-poll window took on every sensor *(probed 2.5.3.133, C-7, 6 sensors)*.
- **A re-paired sensor stays awake long enough to be configured, but sends no check-in.** Hubitat calls the driver's `configure()` on a re-pair, 0.85 s before the Device Announce. A configuration sent from it right away took, and the long poll read back 24. A factory-reset sensor sent no check-in for over an hour after it re-paired *(probed 2.5.3.133, C-7, one sensor)*.
- **Not every sensor checks in.** Of 7 sensors on two other hubs, 6 sent a check-in within an hour of a driver update; the seventh sent hourly temperature reports and no check-in, so a driver that configures only at check-ins never reaches it. One of the 6 took the configuration at its check-in and still read a long poll of 8 *(probed 2.5.3.133, C-7, 7 sensors)*.
- **Reads sent right after a report are answered at a 5 min long poll.** With the long poll set to 1200 quarter-seconds, a driver sent four attribute reads as soon as a zone status change notification reached `parse()`; the temperature, battery voltage and zone status answers arrived 0.6 to 1.1 s later (the fourth, the long poll, logs nothing), so the sensor polls its parent right after it transmits *(probed 2.5.3.133, C-7, one sensor, one trial)*. A burst the size of a full configuration was not tried this way.
- Zigbee2MQTT sends this model a long poll interval of 24 quarter-seconds (6 s) and a check-in interval of 13200, noting it ships at 8 and that ZHA also sets 24 *(community: [zigbee-herdsman-converters universal_electronics_inc.ts](https://github.com/Koenkk/zigbee-herdsman-converters/blob/master/src/devices/universal_electronics_inc.ts))*.

## Ring Alarm contact sensors (Z-Wave)

**The outdoor and indoor sensors are different products on the same built-in driver.** Hubitat picked "Ring Alarm Contact Sensor G2" for both *(probed 2.5.3.151, C-7, Z-Wave JS, three sensors)*:

| Sensor | Manufacturer / product type / product id | Firmware | SDK |
|---|---|---|---|
| Outdoor Contact Sensor | `0x0346` / `0x0C01` / `0x0301` | 1.24 | 7.15.4 |
| Contact Sensor (2nd Gen) | `0x0346` / `0x0201` / `0x0301` | 1.15 | 7.12.4, hardware 4 |

*(probed 2.5.3.151, C-7, zwave-js Manufacturer Specific and Version values)*. zwave-js has a device file for the outdoor sensor under product type `0x0C01` *(community: [zwave-js `outdoor_contact_sensor.json`](https://github.com/zwave-js/zwave-js/blob/master/packages/config/config/devices/0x0346/outdoor_contact_sensor.json))*.

- Both sleep, with a 43,200 s (12 h) wake-up interval, and pair S2 Authenticated *(probed 2.5.3.151, C-7, three sensors)*.
- **Under Z-Wave JS, both report open and closed through the G2 driver** once interviewed: open is a Home Security Notification Report with state Intrusion, closed is state idle with event parameter `0x02`, each S2-encapsulated inside a Supervision Get *(probed 2.5.3.151, C-7, zwave-js 15.32.4, two outdoor and one indoor sensor)*.
  - The first frame after a sleep was sometimes rejected (`Security2CC_NoSPAN`) and resent with a SPAN extension a moment later; the event still arrived once.
  - One report sometimes reached the driver more than once: one closed report logged "contact became" three times within 17 ms (closed, open, closed) and stored one event; another stored two identical closed events *(probed 2.5.3.151, C-7, indoor sensor)*.
- **Pulling and refitting a battery made each outdoor sensor send a Wake Up Notification**, which let zwave-js finish an interview stuck after the switch to Z-Wave JS. On one sensor a Power Management "power applied" report preceded it *(probed 2.5.3.151, C-7, two outdoor sensors)*.
  - Opening and closing the door sent reports but no Wake Up Notification, on both outdoor sensors, and neither did one press of the setup button on one sensor.
- The zwave-js device file's only wake-related setting is parameter 5, "One-Time Wakeup Delay" (5–65,535 s, default 1,500), and its metadata gives no manual wake-up procedure *(community: [zwave-js `outdoor_contact_sensor.json`](https://github.com/zwave-js/zwave-js/blob/master/packages/config/config/devices/0x0346/outdoor_contact_sensor.json))*.

## Matter

The built-in generic Matter temperature/humidity driver reads endpoint 1 only. An IKEA TIMMERFLOTTE exposes temperature on endpoint 1 and humidity on endpoint 2 (cluster `0x0307`), so with the built-in driver humidity never arrives. Switching the device to the community driver "IKEA TIMMERFLOTTE Matter Temp+Hum+Bat", which reads both endpoints, made humidity arrive at once *(probed firmware not recorded, one TIMMERFLOTTE, device state and attribute events)*.

### Roborock Qrevo 2 Pro (Matter robot vacuum)

- Paired over Matter it is one endpoint (`01`) with clusters `0003,001D,002F,0054,0055,0061,0150` *(probed 2.5.3.140, C-8 Pro, one robot)*.
- **Service Area (0x0150)** has feature map `0x04` (Maps only: no SelectWhileRunning, no ProgressReporting) and attribute list `00, 01, 02` plus the globals, so it reports `SupportedAreas`, `SupportedMaps` and `SelectedAreas` but not `CurrentArea` or `Progress`. Each area carries a `LocationName` (the room name from the Roborock app), a null floor number and area type, no landmark, and map ID 0; the one map is named after the floor in the Roborock app *(probed 2.5.3.140, C-8 Pro, one robot)*.
- **With two saved maps, `SupportedAreas` holds one map's rooms at a time.** `SupportedMaps` lists both maps, but each `SupportedAreas` report replaces the whole list with the rooms of one map, so a controller shows the other floor with no rooms; Apple Home, paired to the same robot, did the same *(probed 2.5.3.161, C-8 Pro, one robot, two hubs' event history)*.
  - **The published map isn't always the loaded one.** More than five minutes after the loaded map changed, a fresh read of `SupportedAreas` still returned the previous map's rooms. Opening the room-name editor for the loaded map in the Roborock app and confirming, with no name changed, made the robot publish that map's rooms at once. The list also changed once about a minute after a map change, for a reason not established *(probed 2.5.3.161, C-8 Pro, one robot, attribute read and two hubs' event history)*.
  - Area IDs don't overlap between maps: map 0 used 1 to 9 and map 1 used 16777217 to 16777219 (0x01000001 to 0x01000003). In Roborock's local protocol the segment numbers do overlap: `get_room_mapping` covers the loaded map only, and both maps start at 1 *(probed 2.5.3.161, C-8 Pro, one robot, device state)*.
  - Area IDs may not be stable on other models: on a Qrevo Curv the same rooms came back with different IDs *(community: [home-assistant/core#164652](https://github.com/home-assistant/core/issues/164652))*.
- **RVC Run Mode** offers Idle (0), Cleaning (1) and Mapping (2), tagged 0x4000, 0x4001 and 0x4002. **RVC Clean Mode** offers 9 modes, "Quiet", "Auto" and "Deep Clean" each for "Vacuum Only", "Mop Only" and "Vacuum and Mop" (modes 1 to 9). **RVC Operational State** accepts Pause, Resume and GoHome (`AcceptedCommandList` `0, 3, 0x80`), reports Stopped, Running, Paused, Error, SeekingCharger, Charging and Docked in its `OperationalStateList`, and has a null `PhaseList` and `CurrentPhase` *(probed 2.5.3.140, C-8 Pro, one robot)*.
- **A room clean reports `Docked` while the robot prepares.** After `SelectAreas` and run mode Cleaning, `OperationalState` went Running, then Docked (0x42) for 3 min while the robot worked at the dock (mop clean mode set), then Running when it left; at the end, run mode Idle and SeekingCharger came together, then Charging. So `Docked` with run mode Cleaning means a job is under way *(probed 2.5.3.140, C-8 Pro, one robot, one run)*.
- **Dust-bin emptying and mop washing are not reported.** After a job the robot docked, emptied its dust bin and washed its mop while `OperationalState` stayed Charging (0x41), with no other report; the EmptyingDustBin (0x43) and CleaningMop (0x44) states are missing from its `OperationalStateList`. Charging or Docked does not mean the dock has finished *(probed 2.5.3.140, C-8 Pro, one robot, two runs, observed at the dock)*.
- **Roborock's own local protocol also gives the room names, with no cloud.** `get_multi_maps_list` returns each map's name and its rooms as `[id, iot_name, iot_name_id, tag]`: `id` is the segment number `get_room_mapping` reports, `iot_name_id` is the cloud room id paired with it there, and `iot_name` is the room name from the Roborock app, the same name the cloud's home data gives. An integration that reads room names from the cloud can read them from the robot instead *(probed 2.5.3.140, C-8 Pro, one robot, through a community driver's raw command)*.
- The built-in "Generic Matter RVC" driver subscribes to Power Source, RVC Run Mode, RVC Clean Mode and RVC Operational State only, not to Service Area, so it has no room selection *(probed 2.5.3.140, C-8 Pro, the hub's Matter log after the driver's configure)*.

## Android TV / Google TV (Remote protocol v2)

The protocol Google's TV remote app and Home Assistant's `androidtv_remote` integration use: TLS on TCP 6467 for pairing and 6466 for the remote session, a self-signed client certificate, and protobuf messages each prefixed by a varint length *(community: [androidtvremote2](https://github.com/tronikos/androidtvremote2))*.

The pairing secret is SHA-256 over the client's and then the TV's RSA modulus and exponent and the last four hex digits of the code shown on screen, so the client needs the TV's public key before it pairs. Leading zero bytes of each number are dropped before hashing *(spec: [AOSP google-tv-pairing-protocol](https://android.googlesource.com/platform/external/google-tv-pairing-protocol/+/refs/heads/main), `PoloChallengeResponse.java`; community: [androidtvremote2 `pairing.py`](https://github.com/tronikos/androidtvremote2/blob/main/src/androidtvremote2/pairing.py))*.

The pairing side is Google's open-source "Polo" protocol; the remote-session messages on 6466 have no public source and were reverse-engineered *(community: [androidtvremote2 credits](https://github.com/tronikos/androidtvremote2#credits))*.

- One Android TV box (model `uiw4020ebx`) serves the same self-signed certificate on 6466 and
  6467: 2048-bit RSA, exponent 65537, CN `atvremote/<MAC>`. It negotiates TLS 1.3 by default and
  also accepts a client that offers only TLS 1.2. The TV's own firmware build was not read *(probed firmware not recorded, openssl s_client from the LAN)*.
- A hand-built TLS 1.2 ClientHello, sent from a Hubitat driver over a plain `rawSocket` with
  `byteInterface: true`, got back ServerHello, Certificate, ServerKeyExchange, CertificateRequest
  and ServerHelloDone in the clear. The certificate parsed with `CertificateFactory`, and its
  modulus matched the one openssl saw. A driver can therefore read the TV's public key
  without the user pasting a certificate *(probed 2.5.2.138, C-7, throwaway driver)*. From 2.5.3.104 the driver can instead read it with
  `rawSocket.getPeerCertificate()` on the TLS pairing socket, which gives it under TLS 1.3 too
  *(probed 2.5.3.104, C-8 Pro, Android TV Remote driver against a mock TV, and a throwaway driver against a TLS 1.3 server)*.
- Over TLS on 6467 with a client certificate the hub generated, `pairing_request`
  (`08 02 10 C8 01 52 ...`: protocol version 2, status 200, service `atvremote`) was answered with
  `08 02 10 C8 01 5A 00`, a `pairing_request_ack` with status 200 *(probed 2.5.2.138, C-7, throwaway driver)*.
- An unpaired client certificate on 6466 is refused during the handshake (see the `rawSocket`
  notes in `hubitat-platform-http-lan.md`) *(probed 2.5.2.138, C-7, throwaway driver)*.
- On the `uiw4020ebx` box (Technicolor "EBOX TV", Android 11, remote service `7.00.956317615`), a
  session opens with `remote_configure` (features 639), `remote_set_active`, then volume, power
  (`remote_start`) and current app (`remote_ime_key_inject`, package name in field 12) within about
  1.4 s of connecting. Pings arrive every 5 s, and kept arriving through 83 minutes of standby
  without the session dropping. POWER is reported back within 0.6 s *(probed 2.5.2.138, C-7,
  Android TV Remote Tester and prototype driver)*.
- The same box never reports the TV's volume: volume and mute keys bring no
  `remote_set_volume_level`, as it passes them to the TV over HDMI-CEC. It sends one only around a
  power change, with range 15 and level 0 (muted) or 15 *(probed 2.5.2.138, C-7, Android TV Remote Tester)*.
- An app-link launch with an `https://` URL opens the app (`https://www.youtube.com` opens
  `com.google.android.youtube.tv`). A bare package name and `market://launch?id=<package>` (the form
  androidtvremote2 sends for a package) are both answered with `remote_error` 7 echoing the request *(probed 2.5.2.138–2.5.2.139, C-7, Android TV Remote Tester and driver)*.
  After every one of 6 such errors the box went quiet or closed the session within 45 s *(probed 2.5.2.138, C-7, Android TV Remote Tester and prototype driver)*.
- On the same box a link in a scheme an installed app registers opens that app (`vnd.youtube://www.youtube.com`
  opens YouTube), while `intent:#Intent;package=<package>;end`, the same with the `MAIN` action and
  `LAUNCHER` category, and `android-app://<package>` are answered with `remote_error` 7 within 40 ms. No
  link form that names only a package opened an app *(probed 2.5.2.139, C-7, Android TV Remote driver 0.1.2)*.
  The box seems to open a link only when an app handles it, so error 7 would mean no app does *(inferred: from the accepted and refused schemes above)*.
- The same box's remote has a button that opens its operator app (`ca.ebox.tv.platform`). Sent from the home
  screen as `remote_key_inject`, none of key codes 131–142, 170, 172, 183–186, 188–203, 229 and 284 opened
  that app or drew any message back *(absent: probed 2.5.2.139, C-7, Android TV Remote driver 0.1.4)*.
- On the same box, the link `ca.ebox.tv.platform://` (the package name used as a scheme) opens the
  operator app; `ebox://`, `eboxtv://`, `ebox-tv://` and `ca.ebox.tv://` are refused with `remote_error` 7.
  `content://android.media.tv/channel` links open the stock `com.android.tv` app, and `https://tv.ebox.ca`
  is accepted but changes no foreground app *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.0)*.
- The package-name scheme is particular to that app, not a general launch form: on the same box
  `com.google.android.youtube.tv://`, `com.android.tv://` and `com.google.android.tvlauncher://` are refused
  with `remote_error` 7 although each app is installed, while `ca.ebox.tv.platform:` with any number of
  slashes opens the EBOX app *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.0)*.
- A Google TV Streamer (Android 14, remote service 7.00.956317615) also answers
  `market://launch?id=<package>` with `remote_error` 7 *(reported: [forum report](https://community.hubitat.com/t/beta-android-tv-remote-google-tv-and-android-tv-local-control/166822/12), firmware 2.5.2.139)*.
- Launching by package name is unreliable beyond these boxes: since a Google Play Store change, many
  apps no longer open from a `market://launch?id=` link, and the app's deep link is the form to use *(community: [Android TV Remote integration docs](https://www.home-assistant.io/integrations/androidtv_remote/); community: [androidtvremote2 #46](https://github.com/tronikos/androidtvremote2/issues/46))*.
- A wrong pairing secret is answered with status 402; the client's earlier pairing still works
  afterwards *(probed 2.5.2.138, C-7, Android TV Remote Tester)*.
- Cutting the box's power ended the session in two ways on different runs: no message at all
  (noticed only by the driver's 20 s idle timer) and a `receive error: Connection reset` about 29 s
  after the cut. The box powers on by itself when power returns, is back on 6466 about 70–75 s
  later, and keeps the pairing *(probed 2.5.2.138, C-7, Android TV Remote Tester and prototype driver)*.
- An app link sent in the first 100 ms of a session, before the box's `remote_configure`, is answered with
  `remote_error` 2 echoing the request, where the same link sent later opens the app *(probed 2.5.2.139, C-7, Android TV Remote driver 0.2.0)*.
  A key sent at the same point, 40 ms after the connection opened, made the box close the session: the client's
  `remote_configure` answer then failed with `send error: Connection or outbound has closed` *(probed 2.5.2.139, C-7, Android TV Remote driver 0.2.0)*.
  The same key and link held until the box's first `remote_start` (message 40), then sent, both worked *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.0 with held commands)*.
- A second connection from the same client while a session was open got the box's `remote_configure`, and the
  client's answer failed with `send error: Connection or outbound has closed` *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.0)*.
- Text is typed with `remote_ime_batch_edit` (message 21) as an insert edit. androidtvremote2 echoes the
  IME and field counters of the box's last message 21, and some fields add the text to theirs while others
  replace it *(community: [androidtvremote2 #25](https://github.com/tronikos/androidtvremote2/pull/25); community: [androidtvremote2 #32](https://github.com/tronikos/androidtvremote2/issues/32))*.
- On the `uiw4020ebx` box (remote service `7.00.999235495`), SEARCH opens the Assistant overlay
  (`com.google.android.katniss`, "Ask me something" with suggestion pills). It listens for speech and closes
  by itself 9–11 s after it opens, and it has no text field *(probed 2.5.2.139, C-7, Android TV Remote Tester 0.5.0 and driver 0.3.2)*.
  BACK on the home screen after it closed once brought an empty message 24, a type the reference proto doesn't list *(probed 2.5.2.139, C-7, Android TV Remote Tester 0.5.0)*.
  The overlay's keyboard icon, selected with the physical remote, opens a text field with the keyboard up *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.2 and 0.3.3)*.
- On that box, a text field taking focus brings a message 20 with the text field status in field 2
  (`counter_field`, value, cursor start and end, label), then a message 21 `{{1:1 2:1}}`. BACK closing the
  keyboard brings a message 21 `{{1:0 2:0}}`; each cursor move brings a message 23 with the new cursor start and
  end and no counter, and each applied edit brings a message 22 with the field status *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.2 and 0.3.3)*.
- On that box, an edit applies with the keyboard up or down when its counters are 0/0, or when its field
  counter is the box's last `counter_field` or a few steps behind it (2 cursor moves behind applied). The
  counters 1/1 of the box's message 21, a field counter 75 behind, and one far ahead of the box's (999) were dropped
  with no reply and no `remote_error`. With 0/0 the box types the text one character at a time (a message 22
  per character); with its own counter it inserts the text at the cursor in one edit *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.2 and 0.3.3)*.
  Accented text (UTF-8) reached these fields intact, and the cursor in the echo counts characters, not bytes. The key DEL (code 67) deletes one character per press and brings a message 22 each time *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.3)*.
- On that box, the EBOX app's own search field (`ca.ebox.tv.platform`) reported itself in message 20 field 2
  with no message 21, and took text sent with its field counter, echoed one character at a time *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.3)*.
- On that box, YouTube's search screen (`com.google.android.youtube.tv`) reported no text field. Text sent
  with counters 0/0 brought no message 22 and no `remote_error`, yet its ASCII letters appeared in the search
  box and its accented letters were dropped (`météo` showed as `mto`) *(probed 2.5.2.139, C-7, Android TV Remote driver 0.3.3)*.
- After a factory reset with no Google account signed in, the same EBOX hid its on-screen keyboard while a
  remote session with the IME feature (4) was connected, showing "use your mobile device's keyboard" in its
  place; with the session closed the keyboard came back. Before the reset, with an account signed in, the
  keyboard showed with the session connected *(probed 2.5.2.139, C-7, Android TV Remote driver 0.4.0)*.
  Home Assistant's `enable_ime` option exists for this case *(community: [HA strings.json](https://github.com/home-assistant/core/blob/dev/homeassistant/components/androidtv_remote/strings.json))*.
- On an NVIDIA SHIELD (Android 11, remote service `7.00.999235495`), text sent while the search box's
  on-screen keyboard was up did not appear. After one BACK closed the keyboard and left the search box on
  screen, the text appeared in the box and the search could be run. The box sent no message 21, and the
  search screen (`com.google.android.katniss`) closed by itself 9 s after it opened *(reported: [forum topic 166822](https://community.hubitat.com/t/166822/37), posts 37–38, driver 0.3.1, hub 2.5.3.103)*.
- A TCL Google TV (model `Smart TV Pro`, Android 14, remote service `7.00.999235495`) with **Settings > System >
  Power & Energy > Energy Modes** below Increased: POWER brought a volume message reporting mute, then the TV
  reset the connection 1.1 s after the key without a `remote_start` off. Connects then timed out after 31.8 s
  until the TV was turned on by hand *(reported: [forum topic 166822](https://community.hubitat.com/t/166822/43), post 43, driver 0.4.0, hub 2.5.2.135)*.
- The same TV with Energy Modes set to Increased kept the session while off: `remote_start` off came 1.2 s
  after POWER, pings went on (one 7.2 s gap), and `remote_start` on came 0.3 s after the next POWER. It
  reports its volume (range 100) in answer to volume keys, opens `https://` links, and answers a package
  name with `remote_error` 7 *(reported: [forum topic 166822](https://community.hubitat.com/t/166822/47), post 47, driver 0.4.0, hub 2.5.2.135)*.
- On that TCL TV and on an onn 4K Plus box (Android 14, remote service `7.00.999235495`), SEARCH from the home
  screen opened `com.google.android.katniss` and showed the Gemini voice prompt, not a text field; neither
  sent a text field status, and text sent then did not appear *(reported: [forum topic 166822](https://community.hubitat.com/t/166822/47), posts 47 and 49, driver 0.4.0, hub 2.5.2.135)*.
- On the onn box, play, pause, HOME, BACK, ENTER and the D-pad keys worked in the Jellyfin app. Text sent
  with `remote_ime_batch_edit` appeared in a Channels DVR text field but not in Jellyfin's *(reported: [forum topic 166822](https://community.hubitat.com/t/166822/49), post 49, driver version not stated, likely 0.4.0 as in posts 43–47)*.

## Samsung Tizen TVs

- A 2020 TU7000 (UN50TU7000FXZC, firmware `T-KTSU2AKUC-2743.0`) announces itself over mDNS only as
  an AirPlay receiver, `_airplay._tcp` on port 47941, with the TV's name as the service name (`Andraye`
  for a TV whose REST name is `[TV] Andraye`) and host `Samsung.local`. Its TXT record has
  `manufacturer=Samsung`, `model=UTU7000`, `fv` (the firmware), `serialNumber`, `deviceid` and `pi`
  (both MAC-shaped), and `pk`, `gid`, `psi`, `features`, `flags`, `srcvers`, `protovers`, `rsf`,
  `gcgl` and `acl` *(probed 2.5.2.139, C-7, throwaway driver and avahi-browse from the LAN)*.
- With the TV on, the same TU7000 answers SSDP as a DIAL receiver and a media renderer, and gives no reply to a search for `urn:samsung.com:device:RemoteControlReceiver:1`, so discovery on that type alone misses it (four `M-SEARCH` at 5 s spacing, while a DIAL search got its reply). Its server string is `Samsung-Linux/4.1, UPnP/1.0, Samsung_UPnP_SDK/1.0` and its DIAL description is at `:7678/nservice/` *(probed firmware not recorded, M-SEARCH from a LAN host, no hub involved)*.
- Neither `deviceid` nor `pi` is the TV's MAC: both differ from the `wifiMac` that
  `GET :8001/api/v2/` reports and from the MAC the TV answers ARP with, and no TXT value matches the
  REST `id` (`uuid:...`). `deviceid` equals the device network ID the hub's built-in AirPlay
  integration gave the TV *(probed 2.5.2.139, C-7, avahi-browse and REST from the LAN, the hub's AirPlay device)*.
  Home Assistant's `samsungtv` integration discovers TVs on `_airplay._tcp` with
  `manufacturer=samsung*`, skips names containing `Soundbar`, and stores `deviceid` as the TV's MAC *(community: [HA core `samsungtv` manifest and `config_flow.py`](https://github.com/home-assistant/core/tree/dev/homeassistant/components/samsungtv))*,
  which on this TV is not the address Wake-on-LAN needs *(inferred: from the MAC comparison above)*.
- In standby the same TV leaves the network: no AirPlay record, no reply to ping, SSDP or port
  8001, and its ARP entry goes stale. The AirPlay record was back within about 10 s of a
  Wake-on-LAN power-on and gone within about 15 s of power-off *(probed 2.5.2.139, C-7, power by the Samsung TV Remote driver, avahi-browse, ping and SSDP from the LAN)*.
- Going to standby, the same TV withdraws its AirPlay record with an mDNS goodbye: a running
  `avahi-browse` reported the removal 19 s after the POWER key, far sooner than a record would
  expire. After 4 minutes in standby, `getMDNSServiceResults` listed the TV again under the same
  name 18 s after a Wake-on-LAN power-on, so standby doesn't trigger the hub's same-name issue
  (see `getMDNSServiceResults` in `hubitat-platform-http-lan.md`) *(probed 2.5.2.139, C-7, Samsung TV Remote driver and avahi-browse from the LAN)*.
  A power cut sends no goodbye, so it would *(inferred: from the platform note, not tested with this TV)*.

## Brother HL-2270DW (IPP)

- The web server is `debut/1.20`: HTTP/1.0 replies with `Connection: close`, and no TLS on 443 *(probed firmware not recorded, raw IPP client on a LAN host)*.
- `/`, `/ipp` and `/ipp/port1` answer Get-Printer-Attributes. `/duerqxesz5090` and `/ipp/print` answer `404 Not Found`, although the printer advertises `rp=duerqxesz5090` on `_ipp._tcp` and lists `/duerqxesz5090` in `printer-uri-supported` *(probed firmware not recorded, raw IPP client on a LAN host)*.
- `ipp-version-supported` is `1.0`, and replies carry version 1.0; an IPP/2.0 request gets status `0x0503` (version not supported). The attributes include no `marker-*` and no page counters. A reply takes about 1 s *(probed firmware not recorded, raw IPP client on a LAN host)*.

## Ecobee (cloud API)

- **`runtime.lastStatusModified` is the time the thermostat last posted its runtime data** *(spec: [Ecobee API, Runtime object](https://www.ecobee.com/home/developer/api/documentation/v1/objects/Runtime.shtml))*. Over 14 polls 5 minutes apart it advanced on 11, every 3 to 8 minutes, including when temperature and humidity were unchanged; on the polls where it had not moved, every value repeated the previous answer. `runtime.runtimeInterval` stepped every 15 minutes *(probed 2.5.3.133, C-8 Pro, one thermostat, 2026-11-24)*.
- A remote sensor's capability has `id`, `type` and `value` and no time of its own *(spec: [Ecobee API, RemoteSensorCapability](https://www.ecobee.com/home/developer/api/documentation/v1/objects/RemoteSensorCapability.shtml))*.

## Awair Element (local API)

- **`GET /air-data/latest` carries `timestamp`, set by the device's clock.** Three reads 20 s apart returned three timestamps, each about 8 s before the read *(probed firmware not recorded, one Awair Element, LAN request, 2026-11-24)*. The device answers the request itself, so there is no cached answer for a device that is off *(inferred: the request goes to the device's own address)*.

## Airthings (cloud API)

- **The `time` of `latest-samples` is the sample time.** With a hub-connected sensor it stepped every 5 minutes while a driver polling every 2 minutes received the same sample in between *(probed 2.5.3.133, C-7, thebearmay Air Things driver 0.0.21 exposing it as `lastPoll`, 2026-11-24)*.

## Hubitat hubs

Per Hubitat staff ([forum, 2024-01-27](https://community.hubitat.com/t/what-is-c8-pro-soc/132597/6)) *(staff: [bravenel](https://community.hubitat.com/t/what-is-c8-pro-soc/132597/6))*:

| Model | SoC | CPU | RAM | Z-Wave | Zigbee |
|---|---|---|---|---|---|
| C-5 | Amlogic A113X | Cortex-A53, 1.416 GHz | 1 GB | 500 series, single US frequency (other regions need a dongle) | 1.2 |
| C-7 | Amlogic A113X | Cortex-A53, 1.416 GHz | 1 GB | 700 series, all regions via settings | 1.2 |
| C-8 | Amlogic A113X | Cortex-A53, 1.416 GHz | 1 GB | 800 series, all regions, external antenna | 3.0 |
| C-8 Pro | Amlogic A113X2 | Cortex-A55, 2.016 GHz | 2 GB | 800 series, all regions, external antenna | 3.0 |

The C-8 Pro uses a faster CPU than the other models *(staff: [bravenel](https://community.hubitat.com/t/what-is-c8-pro-soc/132597/6))*. A user in the same thread reports the C-8 Pro Ethernet still links at 100 Mb/s *(community: [forum](https://community.hubitat.com/t/what-is-c8-pro-soc/132597/18))*.
