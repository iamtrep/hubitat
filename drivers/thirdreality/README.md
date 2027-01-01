<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# ThirdReality Drivers

Hubitat Elevation drivers for ThirdReality Zigbee devices.

## Drivers

- `ThirdReality_3RSP02028BZ.groovy` — **Third Reality Energy-Monitoring Smart Plug Gen2 (US/EU) and Gen3 (US/UK/EU)**: Zigbee on/off plug with power monitoring. Gen2 `3RSP02028BZ`/`3RSPE01044BZ`; Gen3 `3RSP02064Z`/`3RSPU01080Z`/`3RSPE02065Z` (plus `3RSP0186Z`/`3RSPJ0187Z`, unfingerprinted)
- `ThirdReality_3RDP01072Z.groovy` — **Third Reality Dual Smart Plug (3RDP01072Z)**: Zigbee dual-outlet plug with per-outlet power monitoring, also for the wall outlets `3RWP01073Z` and `3RWP2073Z` (the latter not tested); each outlet is a component child. Shared line voltage/frequency live on the parent. Requires the outlet component driver below.
- `ThirdReality_Outlet_Component.groovy` — **Third Reality Outlet (Component)**: child device for one outlet of the 3RDP01072Z — switch plus per-outlet power, current, energy, and power factor
- `ThirdReality_3RPL01084Z.groovy` — **ThirdReality Presence Sensor R3 (3RPL01084Z)**: 60 GHz mmWave presence sensor with RGB night-light, illuminance, and TVOC air quality (Zigbee 3.0)
- `ThirdReality_3RVS01031Z.groovy` — **Third Reality Vibration Sensor (3RVS01031Z)**: `acceleration` and `motion`, battery level and voltage, the sensor's cool-down time (a longer one joins a running appliance's short stops into one run), optional X/Y/Z acceleration (about one event a second while vibrating) and optional online/offline health status. Sensitivity and the beeper are switches inside the case
- `ThirdReality_3RWS18BZ.groovy` — **Third Reality Water Leak Sensor (3RWS18BZ)**: wet/dry, battery level and voltage, siren on/off and duration (firmware 1.00.66 or later), siren test, optional online/offline health status (off by default). The sensor sleeps, so a siren change reaches it after its next check-in, or when its button is pressed

## Plug readings

- **Power factor under 1 W is reported as 0.** An idle plug sends a stream of meaningless power factor values; the drivers replace them with 0 so they don't fill the event history.
- **Reset Energy** resets the plug's own meter. Older plug firmware ignores the command and keeps its total.
- **The dual plug can turn an outlet off by itself.** From plug firmware 1.00.60, when both outlets together draw over 16 A for 2 minutes or 20 A for 10 seconds, the one drawing more goes off. The driver shows it as a physical off.

## License

MIT — see individual source files for the full license text.

See the [full driver index](../README.md).
