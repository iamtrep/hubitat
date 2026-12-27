<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Sensor Aggregator & Sensor Filter

Hubitat Elevation apps for combining multiple sensor readings into a single virtual device.

## Apps

<!-- AUTO:sensors-index -->
| File | App | Description |
|---|---|---|
| `MotionFusionChild.groovy` | **Motion Fusion Child (child)** | Combine PIR and mmWave inputs into a single motion output using configurable fusion algorithms |
| `SensorAggregator.groovy` | **Sensor Aggregator** | Manage sensor aggregators - apps that aggregate sensor values and save the result to a single virtual device |
| `SensorAggregatorChild.groovy` | **Sensor Aggregator Child (child)** | Aggregate sensor values and save to a single virtual device |
| `SensorAggregatorDiscreteChild.groovy` | **Sensor Aggregator Discrete Child (child)** | Aggregate discrete sensor values (contact, motion, tilt, etc) and save to a single virtual device |
| `SensorFilterChild.groovy` | **Sensor Filter Child (child)** | Apply moving average or median filter to sensor data |
| `SensorFilterManager.groovy` | **Sensor Filters** | Manages multiple sensor filter instances |
<!-- /AUTO -->

### Sensor Aggregator (parent/child)

Aggregates values from multiple sensors of the same type and writes the result to a single virtual output device.

**Parent:** `SensorAggregator.groovy` — container app that manages child instances.

**Continuous Child:** `SensorAggregatorChild.groovy` — for numeric sensor values.

| Capability | Attribute | Output Driver |
|---|---|---|
| Carbon Dioxide Measurement | `carbonDioxide` (ppm) | Virtual Omni Sensor |
| Illuminance Measurement | `illuminance` (lux) | Virtual Illuminance Sensor |
| Relative Humidity Measurement | `humidity` (%) | Virtual Humidity Sensor |
| Temperature Measurement | `temperature` (°F/°C) | Virtual Temperature Sensor |

Aggregation methods: **average**, **median**, **min**, **max**

Also computes and logs standard deviation across included sensors.

**Discrete Child:** `SensorAggregatorDiscreteChild.groovy` — for binary/enum sensor values.

| Capability | Attribute | Values | Output Driver |
|---|---|---|---|
| Acceleration Sensor | `acceleration` | inactive / active | Virtual Acceleration Sensor |
| Contact Sensor | `contact` | closed / open | Virtual Contact Sensor |
| Motion Sensor | `motion` | inactive / active | Virtual Motion Sensor |
| Presence Sensor | `presence` | not present / present | Virtual Presence |
| Shock Sensor | `shock` | clear / detected | Virtual Shock Sensor |
| Water Sensor | `water` | dry / wet | Virtual Moisture Sensor |

Aggregation methods:
- **any** — target value if *any* sensor matches
- **all** — target value only if *every* sensor matches
- **majority** — target value if more than 50% match
- **threshold** — target value if a configurable percentage match

#### Common features

- **Quiet sensor exclusion** — a sensor that has been silent for longer than its quiet limit is left out until it reports again. What counts as silent differs:
  - **Continuous Child:** only reports of the aggregated value count, unchanged values included. Temperature or battery reports don't keep a sensor with a frozen humidity in the result. A sensor whose driver has `healthStatus` is also left out as soon as it reads `offline`; `online` doesn't keep it in.
  - **Discrete Child:** any event counts, battery reports and check-ins included, since a contact or leak sensor reports its value only when it changes. When the driver has `healthStatus`, that decides instead: left out while `offline`, counted while `online`.
  - **The limit** is **Exclude a sensor after at least** (default 60 minutes, never under 30). Once the app has seen 5 gaps between a sensor's reports, it lengthens the limit to twice the second-longest of the last 48 gaps when that is longer, so a sensor that reports rarely is not dropped early. **Forget the sensors' learned gaps** goes back to the setting, for example after a sensor's reporting interval changes.
- **Periodic check** — every 15 minutes the app checks each sensor's last report and value and updates the output if the result changed. It sends no command to the sensors. A silent sensor is excluded on time even when no other sensor reports.
- **No sensor reports** — when every sensor is excluded, the output keeps its last value. A notification goes out when this starts and when a sensor reports again, and an optional switch is on while it lasts.
- **Notifications** — optional alerts (via a notification device) when any sensor is excluded or when all sensors are excluded.
- **Auto child device** — can automatically create a virtual child device as the output if none is selected.
- **Force update** button in the app UI to recalculate on demand.
- Configurable log level (warn / info / debug / trace).

**Motion Fusion Child:** `MotionFusionChild.groovy` — combines PIR and mmWave motion inputs from a dual-sensor device (e.g. Aqara FP300) into a single motion output using configurable fusion algorithms.

---

### Sensor Filters (parent/child)

Applies a sliding-window filter to a single sensor's numeric attribute and writes the smoothed value to a virtual device.

**Parent:** `SensorFilterManager.groovy` — container app that manages filter instances.

**Child:** `SensorFilterChild.groovy` — the filter itself.

- **Filter types:** moving average, median
- **Window size:** 3–25 samples (odd numbers)
- **Window decay:** oldest sample is automatically dropped after a configurable number of minutes of inactivity, and the filtered value is recalculated.
- Works with any device attribute (auto-detected from the selected source device).

## Installation

1. Install the **parent** app code on your Hubitat hub (Sensor Aggregator and/or Sensor Filters).
2. Install the corresponding **child** app code (Continuous Child, Discrete Child, Motion Fusion Child, and/or Sensor Filter Child).
3. Add the parent app from **Apps > Add User App**.
4. Create child instances from within the parent app's UI.

## License

MIT — see individual source files for the full license text.
