<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Apps

Hubitat Elevation apps for home automation, monitoring, and hub administration.

## Standalone Apps

<!-- AUTO:apps-table -->
| App | Description |
|---|---|
| **Attribute Logger (parent/child)** | Manages multiple Attribute Logger app instances |
| **Bathroom Lighting Shadow** | Runs multiple lighting-control policies in parallel against shared sensors, drives an auto-created virtual switch per policy, and scores each policy without touching real lights. |
| **Battery Change Logger** | Monitors battery levels and logs replacements to app history and an on-hub JSON file |
| **Contact State Setter** | Sets selected contact sensors open or closed by injecting a contact event via sendEvent. |
| **Humidity-Based Fan Controller** | Controls a bathroom extractor fan based on humidity levels compared to a reference sensor |
| **Mirror Switch** | Keeps a group of on/off devices in sync; any member changing drives the rest to match. |
| **mmWave Sensor Comparison** | Subscribes to several co-located presence/motion sensors and derives comparative metrics: activation latency, agreement, and sustained-occupancy hold. |
| **Startup and Shutdown Monitor** | Controls a virtual contact sensor based on system events related to startup, shutdown and reboot |
| **Switch Monitor** | Monitors switches that must remain on or off, organized in groups with independent timing, notifications, and load monitoring. |
<!-- /AUTO -->

More on some of these: [Humidity-Based Fan Controller](HumidityFanController.md), [Mirror Switch](MirrorSwitch.md), [Startup and Shutdown Monitor](StartupShutdownMonitor.md), [Switch Monitor](SwitchMonitor.md).

## Subfolders

<!-- AUTO:apps-subfolders -->
| Folder | Description |
|---|---|
| [EnergyFromPower/](./EnergyFromPower/) | Builds an energy total (kWh) from a power meter's readings and publishes it on an energy meter device |
| [FridgeMonitor/](./FridgeMonitor/) | A fridge's compressor starts, runs, defrosts and door from its plug's power and door contacts, with alerts |
| [HubEventArchive/](./HubEventArchive/) | Keeps hub and location events past the hub's own limits, in capped File Manager files |
| [HubInspector/](./HubInspector/) | Comprehensive hub diagnostics: inventory, performance tracking, network analysis, and snapshot comparison |
| [HvacInterlock/](./HvacInterlock/) | Gates heating and cooling equipment by season and open windows |
| [HvacPeakPreheat/](./HvacPeakPreheat/) | Holds a thermostat through a Hydro-Québec Winter Credit peak event, by the anchor window's plan |
| [HvacScheduler/](./HvacScheduler/) | Thermostat schedules with profiles, holds and an API |
| [HvacSeasonManager/](./HvacSeasonManager/) | Publishes the heating and cooling season on a device, from dates and the outdoor temperature |
| [HydroPeakEvents/](./HydroPeakEvents/) | Publishes Hydro-Québec peak events and their phases on a device |
| [IndoorAirQualityController/](./IndoorAirQualityController/) | Runs ventilation in stages from indoor CO2 and warns when a window should be opened or the air is too dry |
| [LoadShedder/](./LoadShedder/) | Keeps switches off while any of a set of reasons holds, then turns back on the ones it turned off |
| [LocationEventMapper/](./LocationEventMapper/) | Holds Location Event Mapper instances, which set virtual contact sensors from location events |
| [LogMonitor/](./LogMonitor/) | Monitor hub logs with multiple filters and output actions |
| [MultiHubInventory/](./MultiHubInventory/) | Read-only cross-hub device inventory, aggregated from each hub's Hub Inspector audit API |
| [PlatformSwitcher/](./PlatformSwitcher/) | Install the latest public release, the latest beta or any stored platform build on this hub |
| [PowerStateMonitor/](./PowerStateMonitor/) | Publishes a load's operating state, read from its power meter with surges filtered out |
| [sensors/](./sensors/) |  |
| [SwitchedHeaterThermostat/](./SwitchedHeaterThermostat/) | Heater switches driven by a Virtual Thermostat and temperature sensors, with alerts |
| [tests/](./tests/) |  |
| [utilities/](./utilities/) |  |
| [WellMonitor/](./WellMonitor/) | Monitors well pump cycles, downstream consumption, tank usage, and emergency shutoff |
| [ZigbeeWorkbench/](./ZigbeeWorkbench/) | Inspect and change any Zigbee device without changing its driver: ZDO tables and descriptors, attributes, reporting, commands, binding |
<!-- /AUTO -->

## License

MIT — see individual source files for the full license text.
