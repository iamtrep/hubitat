<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Sinopé Drivers

Hubitat Elevation drivers for Sinopé Zigbee devices.

## Drivers

- `Sinope_DM2500ZB.groovy` — **Sinope Dimmer (DM2500ZB)**: Zigbee dimmer switch
- `Sinope_RM3250ZB.groovy` — **Sinope Load Controller (RM3250ZB)**: Zigbee 50A load controller with energy meter
- `Sinope_RM3500ZB.groovy` — **Sinope Water Heater Controller (RM3500ZB)**: Zigbee water heater controller with energy meter, water temperature and leak sensor
- `Sinope_SP2600ZB.groovy` — **Sinope Smart Plug (SP2600ZB)**: Zigbee smart plug with power and energy metering (SP2600ZB, SP2610ZB). Prototype, not yet run on a device; reports from owners are welcome
- `Sinope_SW2500ZB.groovy` — **Sinope Switch (SW2500ZB)**: Zigbee on/off switch
- `Sinope_TH112xZB.groovy` — **Sinope Thermostat (TH112xZB)**: Zigbee line-voltage thermostat (TH1123ZB, TH1124ZB and their G2 versions)
- `Sinope_TH13X0ZB.groovy` — **Sinope Floor Thermostat (TH13X0ZB)**: Zigbee floor-heating thermostat (TH1300ZB, TH1320ZB-04)
- `Sinope_TH1400ZB.groovy` — **Sinope Low Voltage Thermostat (TH1400ZB)**: Zigbee 24 VAC thermostat with main and auxiliary outputs for hydronic, electric floor (via relay), baseboard (via relay) and furnace heating. Output polarity is set on the thermostat. Prototype, not yet run on a device; reports from owners are welcome
- `Sinope_VA422xZB.groovy` — **Sinope Water Valve (VA422xZB)**: Zigbee water valve with optional flow sensor support

The RM3250ZB and RM3500ZB drivers are not in HPM: install them from their import URLs. The HPM package "Zigbee Driver for Sinope device" by Samuel C Auclair also covers these two devices and the TH1123ZB / TH1124ZB thermostats.

The SP2600ZB and TH1400ZB drivers are not in the Sinopé package. In HPM, choose Install, then From a URL, and enter the one for your device:

    https://raw.githubusercontent.com/hubitrep/hubitat/refs/heads/main/sinope/packageManifest-SP2600ZB.json
    https://raw.githubusercontent.com/hubitrep/hubitat/refs/heads/main/sinope/packageManifest-TH1400ZB.json

## Thermostat display backlight

The TH112xZB, TH13X0ZB and TH1400ZB drivers set the screen's backlight mode with the **Display backlight** preference or the `setBacklightMode` command. The command also saves the preference, so a mode set by an automation stays until something changes it.

| Mode | TH1123ZB-G2, TH1124ZB-G2 | TH1123ZB, TH1124ZB (first generation) |
|---|---|---|
| **Always on** (default) | Bright with the room lit, dim in the dark | Full brightness, day and night |
| **Bedroom** | Bright with the room lit, off in the dark; a button press turns it on, dim | Not available |
| **On demand** | Dim; with the room lit, a button press brightens it | Off until a button press turns it on, at full brightness |

- Only the G2 models have Bedroom. The command lists it for every thermostat, because a hub shows one command list per driver; on any other model it sets and saves On demand.
- The floor (TH13X0ZB) and low-voltage (TH1400ZB) thermostats have Always on and On demand. How bright their screens get in each mode has not been checked.
- For a first-generation thermostat in a bedroom, either choose On demand, or have an automation call `setBacklightMode` with `On demand` at night and `Always on` in the morning.

## License

Mixed. Each file's header is authoritative. `Sinope_TH112xZB.groovy`, `Sinope_TH13X0ZB.groovy`, `Sinope_TH1400ZB.groovy` and `Sinope_VA422xZB.groovy` derive from upstream community work and remain under the **Apache License 2.0**; the rest are released under the **MIT License**.

See the [full driver index](../README.md).
